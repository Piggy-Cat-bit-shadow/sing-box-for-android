package io.nekohasekai.sfa.utils

import io.nekohasekai.libbox.CommandServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The client-side record of what the core said is ACTUALLY running.
 *
 * It is written only from the JSON outcome of
 * `CommandServer.applyServiceChangeReportWithRequest` (`ok`, `report.instanceId`,
 * `report.activeRevision`) in [BoxService]. A snapshot is kept only when the receipt's
 * `activeRevision` equals the sha256[:16] revision of the document that was applied: the UI
 * selection (`Settings.selectedProfile`), a file on disk, or a document that was only previewed can
 * never enter this store. A refused/recovered/interrupted apply clears it unless the receipt still
 * names the same running instance and revision (a retained old generation).
 *
 * This is the fallback source for cores without `CommandServer.RunningInboundsSnapshot()` - the
 * kernel runtime snapshot, when present, is authoritative and consumed first.
 */
object ActiveCoreRuntime {
    private val access = Any()

    private var commandServer: CommandServer? = null
    private var applied: AppliedProfile? = null

    data class AppliedProfile(
        val instanceId: String,
        val activeRevision: String,
        val content: String,
    ) {
        /** The content carries the profile's inbound users: never let data-class toString print it. */
        override fun toString(): String =
            "AppliedProfile(instanceId=$instanceId, activeRevision=$activeRevision, content=<redacted ${content.length} chars>)"
    }

    fun attachCommandServer(server: CommandServer) {
        synchronized(access) { commandServer = server }
    }

    fun detachCommandServer(server: CommandServer? = null) {
        synchronized(access) {
            if (server == null || commandServer === server) {
                commandServer = null
            }
        }
    }

    fun commandServer(): CommandServer? = synchronized(access) { commandServer }

    /** The service is gone: there is no running generation any more. */
    fun clearAppliedProfile() {
        synchronized(access) { applied = null }
    }

    /** Process/service gone: drop both the command-server handle and the receipt snapshot. */
    fun clearAll() {
        synchronized(access) {
            applied = null
            commandServer = null
        }
    }

    fun appliedProfile(): AppliedProfile? = synchronized(access) { applied }

    /**
     * Feed one `applyServiceChangeReportWithRequest` outcome. Called under BoxService's own
     * serialisation (one apply at a time); the snapshot itself is guarded for readers.
     */
    fun recordApplyOutcome(content: String, outcomeDocument: String) {
        val root =
            runCatching { Json.parseToJsonElement(outcomeDocument) as? JsonObject }.getOrNull()
                ?: return
        val ok = (root["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        val report = root["report"] as? JsonObject
        val instanceId = (report?.get("instanceId") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val activeRevision = (report?.get("activeRevision") as? JsonPrimitive)?.contentOrNull.orEmpty()
        synchronized(access) {
            if (ok) {
                applied =
                    if (instanceId.isNotEmpty() && activeRevision == ProfileApply.revisionOf(content)) {
                        AppliedProfile(instanceId, activeRevision, content)
                    } else {
                        null
                    }
            } else {
                val old = applied
                // A retained/rejected apply leaves the old instance in place: its identity and
                // revision still match, so keep it. Anything else is no longer trustworthy.
                if (old == null || instanceId.isEmpty() || instanceId != old.instanceId || activeRevision != old.activeRevision) {
                    applied = null
                }
            }
        }
    }
}

/**
 * Parses the two runtime snapshot shapes:
 *  A. the kernel document (`RunningInboundsSnapshot`, JSON, users included in-process only);
 *  B. the raw applied profile document for the receipt-backed fallback (commented JSON, users
 *     under `inbounds[].users`, listen/listen_port/tls.enabled).
 */
object SubscriptionInboundParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    const val KERNEL_SNAPSHOT_API_VERSION = 1

    /**
     * Parses the kernel runtime snapshot strictly. Throws [RuntimeSnapshotException] for anything
     * the client cannot trust (not JSON, supported != true, unknown/missing apiVersion, malformed
     * fields): such an answer must be reported, never silently replaced by the receipt snapshot.
     *
     * A valid document may have an empty instanceId (no STARTED instance) or empty inbounds (the
     * running instance has no HTTP/Mixed inbound). Both are authoritative answers.
     */
    fun parseKernelSnapshot(document: String): RuntimeInboundSnapshot {
        val root =
            try {
                json.parseToJsonElement(document) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: throw RuntimeSnapshotException("kernel runtime inbound snapshot is not a JSON object")
        val supported = (root["supported"] as? JsonPrimitive)?.booleanOrNull ?: false
        if (!supported) {
            throw RuntimeSnapshotException("kernel runtime inbound snapshot is unsupported (supported=false)")
        }
        val apiVersion = (root["apiVersion"] as? JsonPrimitive)?.intOrNull
        if (apiVersion != KERNEL_SNAPSHOT_API_VERSION) {
            throw RuntimeSnapshotException(
                "unsupported kernel runtime inbound snapshot apiVersion=${apiVersion ?: "missing"} " +
                    "(client supports $KERNEL_SNAPSHOT_API_VERSION)",
            )
        }
        val instanceId = (root["instanceId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val activeRevision = (root["activeRevision"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val rawInbounds = root["inbounds"]
        if (rawInbounds != null && rawInbounds !is JsonArray) {
            throw RuntimeSnapshotException("kernel runtime inbound snapshot has a malformed inbounds field")
        }
        val inbounds =
            (rawInbounds as? JsonArray).orEmpty().mapNotNull { element ->
                val item = element as? JsonObject
                    ?: throw RuntimeSnapshotException("kernel runtime inbound snapshot has a malformed inbound entry")
                val type = (item["type"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
                if (type != "http" && type != "mixed") return@mapNotNull null
                RuntimeInbound(
                    tag = (item["tag"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    type = type,
                    listen = (item["listen"] as? JsonPrimitive)?.contentOrNull,
                    addresses = (item["addresses"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    port = (item["port"] as? JsonPrimitive)?.intOrNull ?: 0,
                    network =
                        (item["network"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                            ?: listOf("tcp"),
                    tls = (item["tls"] as? JsonPrimitive)?.booleanOrNull ?: false,
                    users =
                        (item["users"] as? JsonArray).orEmpty().mapNotNull { user ->
                            val objectUser = user as? JsonObject ?: return@mapNotNull null
                            RuntimeInboundUser(
                                username = (objectUser["username"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                                password = (objectUser["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            )
                        },
                    // Missing capability is NOT assumed: it must be reported as unavailable by the
                    // selector (`no-http1`), because HTTP/2-only inbounds cannot answer HTTP/1.1
                    // proxy requests or CONNECT.
                    httpVersions =
                        (item["httpVersions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull },
                )
            }
        return RuntimeInboundSnapshot(instanceId, activeRevision, inbounds, "kernel")
    }

    /**
     * Inbounds as the confirmed document declares them. This is the old-core fallback; it cannot
     * know a dynamic (listen_port 0) bound port or a listener that failed, so the selector refuses
     * those instead of guessing (the kernel snapshot path reports the real port/state).
     */
    fun inboundsFromContent(content: String): List<RuntimeInbound>? {
        val root =
            runCatching {
                json.parseToJsonElement(normalizeConfigJson(content)) as? JsonObject
            }.getOrNull() ?: return null
        val array = root["inbounds"] as? JsonArray ?: return emptyList()
        val result = ArrayList<RuntimeInbound>()
        for (element in array) {
            val item = element as? JsonObject ?: continue
            val type = (item["type"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
            if (type != "http" && type != "mixed") continue
            val listen = (item["listen"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
            val port = (item["listen_port"] as? JsonPrimitive)?.intOrNull ?: 0
            val tls = ((item["tls"] as? JsonObject)?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: false
            val users =
                (item["users"] as? JsonArray).orEmpty().mapNotNull { user ->
                    val objectUser = user as? JsonObject ?: return@mapNotNull null
                    RuntimeInboundUser(
                        username = (objectUser["username"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                        password = (objectUser["password"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    )
                }
            val versions =
                when (val version = item["version"]) {
                    is JsonArray -> version.mapNotNull { (it as? JsonPrimitive)?.intOrNull }.toSet()
                    is JsonPrimitive -> setOfNotNull(version.intOrNull)
                    else -> null
                }
            // mixed always serves HTTP/1.x + SOCKS; an http inbound's `version` list is its HTTP
            // capability (default [1,2]; version [2] is HTTP/2-only = no HTTP/1.1 CONNECT proxy).
            val httpVersions =
                if (type == "mixed") {
                    listOf(1, 2)
                } else if (versions == null || versions.isEmpty()) {
                    // sing-box HTTPInboundOptions.Versions(): len(version)==0 -> default [1,2].
                    // An explicit "version": [] is therefore the same as an absent field.
                    listOf(1, 2)
                } else {
                    versions.sorted()
                }
            result +=
                RuntimeInbound(
                    tag = (item["tag"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                    type = type,
                    listen = listen,
                    addresses = loopbackCandidates(listen),
                    port = port,
                    network = listOf("tcp"),
                    tls = tls,
                    users = users,
                    httpVersions = httpVersions,
                )
        }
        return result
    }

    private fun loopbackCandidates(listen: String): List<String> {
        val cleaned = listen.trim().removePrefix("[").removeSuffix("]")
        return when (cleaned) {
            "", "*", "0.0.0.0", "localhost" -> listOf("127.0.0.1")
            "::", "::0", "0:0:0:0:0:0:0:0" -> listOf("::1")
            else -> listOf(cleaned)
        }
    }

    /**
     * sing-box accepts comments in its configuration JSON. Strip comments and trailing commas the
     * same way (outside of string literals) so a valid running document can be read here too.
     */
    internal fun normalizeConfigJson(text: String): String {
        val noComments = StringBuilder(text.length)
        var index = 0
        var inString = false
        var escaped = false
        while (index < text.length) {
            val c = text[index]
            if (inString) {
                noComments.append(c)
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                index++
                continue
            }
            if (c == '"') {
                inString = true
                noComments.append(c)
                index++
                continue
            }
            if (c == '/' && index + 1 < text.length && text[index + 1] == '/') {
                while (index < text.length && text[index] != '\n') index++
                continue
            }
            if (c == '/' && index + 1 < text.length && text[index + 1] == '*') {
                index += 2
                while (index + 1 < text.length && !(text[index] == '*' && text[index + 1] == '/')) index++
                index += 2
                continue
            }
            noComments.append(c)
            index++
        }
        val out = StringBuilder(noComments.length)
        inString = false
        escaped = false
        for (position in 0 until noComments.length) {
            val c = noComments[position]
            if (inString) {
                out.append(c)
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            if (c == '"') {
                inString = true
                out.append(c)
                continue
            }
            if (c == ',') {
                var next = position + 1
                while (next < noComments.length && noComments[next].isWhitespace()) next++
                if (next < noComments.length && (noComments[next] == '}' || noComments[next] == ']')) {
                    continue
                }
            }
            out.append(c)
        }
        return out.toString()
    }
}

/**
 * The ONE runtime snapshot source the fetcher reads. Precedence:
 *
 *  1. `CommandServer.runningInboundsSnapshot()` (lead's additive kernel API; called reflectively so
 *     this client still compiles and runs against an old AAR without that Java method). A supported
 *     answer is authoritative: empty instanceId means no running core -> null; an empty inbounds
 *     array stays an empty list (the selector reports it as unavailable).
 *  2. ONLY when the Java method genuinely does not exist (old AAR): the receipt-confirmed applied
 *     document snapshot.
 *
 * If the method exists but invocation fails, the document is not JSON, `supported != true`, the
 * `apiVersion` is not 1, or the schema is malformed, a [RuntimeSnapshotException] is thrown. The
 * fetcher reports that as RUNTIME_UNAVAILABLE - it must not silently fall back to an older
 * receipt snapshot (which could route through an endpoint the core is no longer serving).
 *
 * The UI selection, the disk file of the selected profile, a default port or the mere existence of
 * a command socket are never consulted.
 */
object AppRuntimeProxySource {
    private const val KERNEL_METHOD = "runningInboundsSnapshot"

    fun current(): RuntimeInboundSnapshot? =
        resolve(ActiveCoreRuntime.commandServer(), ActiveCoreRuntime.appliedProfile())

    /** [server] is Any? so the compatibility rules can be unit-tested with a plain fake object. */
    internal fun resolve(server: Any?, applied: ActiveCoreRuntime.AppliedProfile?): RuntimeInboundSnapshot? {
        if (server != null) {
            val method =
                server.javaClass.methods.firstOrNull {
                    it.name == KERNEL_METHOD && it.parameterCount == 0
                }
            if (method != null) {
                val document =
                    try {
                        method.invoke(server) as? String
                            ?: throw RuntimeSnapshotException("kernel runtime inbound snapshot returned no document")
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        val cause = e.targetException ?: e
                        throw RuntimeSnapshotException(
                            "kernel runtime inbound snapshot failed: ${cause.javaClass.simpleName}: ${cause.message.orEmpty()}".trim(),
                        )
                    } catch (e: RuntimeSnapshotException) {
                        throw e
                    } catch (e: Throwable) {
                        throw RuntimeSnapshotException(
                            "kernel runtime inbound snapshot failed: ${e.javaClass.simpleName}: ${e.message.orEmpty()}".trim(),
                        )
                    }
                val snapshot = SubscriptionInboundParser.parseKernelSnapshot(document)
                // Authoritative: no STARTED instance means there is no proxy, not "ask the old snapshot".
                return snapshot.takeIf { it.instanceId.isNotEmpty() }
            }
            // method == null: genuinely missing on an old AAR -> the receipt snapshot may answer.
        }
        applied ?: return null
        val inbounds =
            SubscriptionInboundParser.inboundsFromContent(applied.content)
                ?: throw RuntimeSnapshotException("the confirmed applied profile document cannot be parsed")
        return RuntimeInboundSnapshot(applied.instanceId, applied.activeRevision, inbounds, "applied-profile")
    }
}
