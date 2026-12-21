package io.nekohasekai.sfa.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Process-unique install operation identity.
 *
 * A plain per-process counter restarts at 1 after the app process is recreated, so a late
 * PackageInstaller broadcast from a previous process could match the id of a new operation. Each
 * process gets a random UUID epoch; ids are `<epoch>-<monotonic local counter>` and therefore never
 * collide across process restarts while keeping the thread-safe monotonic counter inside a process.
 */
class OperationIdentityFactory(
    private val epoch: String = UUID.randomUUID().toString(),
) {
    private val gate = InstallOperationGate()

    fun next(): String = "$epoch-${gate.begin()}"
}

/** What an unfinished system/privileged install left on disk before the process died. */
@Serializable
enum class InstallJournalPhase {
    /** PackageInstaller session created, not yet committed. */
    PREPARED,

    /** PackageInstaller session.commit() was called; result callback not yet observed. */
    COMMITTED,

    /** The receiver observed STATUS_PENDING_USER_ACTION. */
    PENDING_USER_ACTION,

    /** Root/Shizuku blocking backend call was started. */
    PRIVILEGED_STARTED,

    /** A privileged call timed out/was interrupted after starting: result is unknown. */
    UNKNOWN_RESULT,
}

@Serializable
data class InstallJournalRecord(
    val operationId: String,
    val versionCode: Int,
    val versionName: String,
    val assetKey: String,
    val phase: InstallJournalPhase,
    val sessionId: Int? = null,
)

/** Distinguishes a missing record from a corrupt journal (a corrupt one must never look empty). */
sealed interface InstallJournalRead {
    data object Missing : InstallJournalRead

    data class Present(val record: InstallJournalRecord) : InstallJournalRead

    data object Corrupt : InstallJournalRead
}

/** File-backed single-record install journal (write temp then rename). */
class InstallJournal(private val file: File) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun readResult(): InstallJournalRead {
        if (!file.isFile) return InstallJournalRead.Missing
        val record = runCatching {
            json.decodeFromString<InstallJournalRecord>(file.readText())
        }.getOrNull()
        return if (record == null || record.operationId.isBlank()) {
            InstallJournalRead.Corrupt
        } else {
            InstallJournalRead.Present(record)
        }
    }

    fun read(): InstallJournalRecord? = (readResult() as? InstallJournalRead.Present)?.record

    @Synchronized
    fun write(record: InstallJournalRecord) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(record))
        if (tmp.renameTo(file)) return
        if (file.exists() && !file.delete()) throw java.io.IOException("Unable to replace $file")
        if (!tmp.renameTo(file)) throw java.io.IOException("Unable to move journal to $file")
    }

    @Synchronized
    fun clear() {
        file.delete()
        File(file.parentFile, file.name + ".tmp").delete()
    }

    companion object {
        const val FILE_NAME = "update-install-journal.json"
    }
}

/**
 * Recovery contract for an install record left behind by a dead process. It is never silently
 * treated as cancelled or successful:
 *  - a PackageInstaller session (PREPARED/COMMITTED/PENDING_USER_ACTION) is a possibly still
 *    existing system session; the user must explicitly abandon it by sessionId (or, if the target
 *    version is already installed, it is simply cleared as completed);
 *  - a privileged call (PRIVILEGED_STARTED/UNKNOWN_RESULT) has an unknown result; the user must
 *    acknowledge that before a new claim is admitted.
 */
sealed interface InstallRecovery {
    val operationId: String
    val versionCode: Int
    val versionName: String

    data class PendingSystemSession(
        override val operationId: String,
        override val versionCode: Int,
        override val versionName: String,
        val sessionId: Int,
    ) : InstallRecovery

    data class UnknownResult(
        override val operationId: String,
        override val versionCode: Int,
        override val versionName: String,
    ) : InstallRecovery
}

object InstallJournalPolicy {
    fun recoveryFor(record: InstallJournalRecord, currentVersionCode: Int): InstallRecovery? {
        if (currentVersionCode >= record.versionCode) return null
        return when (record.phase) {
            InstallJournalPhase.PREPARED,
            InstallJournalPhase.COMMITTED,
            InstallJournalPhase.PENDING_USER_ACTION,
            -> record.sessionId?.let {
                InstallRecovery.PendingSystemSession(
                    record.operationId,
                    record.versionCode,
                    record.versionName,
                    it,
                )
            } ?: InstallRecovery.UnknownResult(record.operationId, record.versionCode, record.versionName)

            InstallJournalPhase.PRIVILEGED_STARTED,
            InstallJournalPhase.UNKNOWN_RESULT,
            -> InstallRecovery.UnknownResult(record.operationId, record.versionCode, record.versionName)
        }
    }
}
