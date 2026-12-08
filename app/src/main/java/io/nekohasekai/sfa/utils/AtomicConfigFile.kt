package io.nekohasekai.sfa.utils

import java.io.File
import java.io.FileOutputStream

/**
 * Replaces a profile file so that an interruption cannot leave a truncated configuration behind.
 *
 * The profile content is the input the core reads at start and the input the client hashes into the
 * revision it asks the core to confirm. A plain `writeText` truncates the file first: a process
 * death, a full disk or an IO error midway leaves a partial document, and the next start either
 * refuses it (best case) or runs something the user never approved.
 *
 * The primitive is the oldest correct one: write a sibling, flush it to the device, then rename over
 * the target. `rename` on the same filesystem is atomic, so a reader sees either the old document or
 * the new one, never a hole. The temporary file is created in the SAME directory on purpose - a
 * rename across filesystems is a copy, and a copy is exactly the non-atomic behaviour this removes.
 */
object AtomicConfigFile {
    private const val SUFFIX = ".tmp"

    fun write(
        target: File,
        content: String,
    ) {
        val directory = target.parentFile ?: error("profile path has no parent directory: $target")
        if (!directory.isDirectory && !directory.mkdirs()) {
            error("cannot create profile directory: $directory")
        }
        // A UNIQUE name per attempt, not `name + ".tmp"`. Two writers of the same profile (the
        // scheduled worker and a manual update) would otherwise open the same temporary file: one
        // wins the rename, the other's rename target no longer exists and throws, and the bytes it
        // wrote may already be inside the winner's inode.
        val temporary = File.createTempFile("${target.name}.", SUFFIX, directory)
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
                stream.fd.sync()
            }
            if (!temporary.renameTo(target)) {
                error("cannot replace $target with the written document")
            }
        } finally {
            // A failed attempt must not leave a sibling that a directory listing would mistake for a
            // second profile, and a successful rename has already removed the name.
            if (temporary.exists()) {
                temporary.delete()
            }
        }
    }

    /**
     * Reads a profile document, or null when it cannot be read as text.
     *
     * Kept next to [write] so callers do not have to decide what a missing file means twice.
     */
    fun read(target: File): String? {
        if (!target.isFile) return null
        return runCatching { target.readText() }.getOrNull()
    }
}
