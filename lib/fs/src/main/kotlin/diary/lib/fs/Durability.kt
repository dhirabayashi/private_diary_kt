package diary.lib.fs

import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Durability primitives (PLAN.md 1.3).
 *
 * On macOS the JDK's `FileChannel.force` issues `fcntl(F_FULLFSYNC)` (falling back to `fsync` only on
 * non-local volumes), so it already flushes the drive's write cache. Verified in M0 against the JDK 25
 * source and by timing with tools/probe, on the JVM and in the native image.
 */
object Durability {
    /** Flushes file contents and metadata to stable storage. */
    fun syncFile(channel: FileChannel) {
        channel.force(true)
    }

    /**
     * Flushes a directory's entries (after creating or renaming a file in it), so the new name
     * survives a power loss.
     */
    fun syncDirectory(dir: Path) {
        FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
    }
}
