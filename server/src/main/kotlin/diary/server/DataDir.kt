package diary.server

import diary.lib.fs.OwnerOnly
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where the diary is kept unless DIARY_DB_PATH and DIARY_IMAGE_DIR say otherwise: `~/.private_diary_kt`, the
 * same place whatever folder the server is started in. The original used the current folder
 * (`./diary.db`, `./data/images`), so a start from elsewhere showed an empty diary (PLAN.md 1.4).
 */
object DataDir {
    /** `~/.private_diary_kt`. */
    val dir: Path get() = Path.of(System.getProperty("user.home"), ".private_diary_kt")

    val DB: String get() = dir.resolve("diary.db").toString()
    val IMAGES: String get() = dir.resolve("images").toString()

    /**
     * Makes `~/.private_diary_kt` (only its owner may enter: the diary and the login secrets) when [dbPath] is in
     * it and it does not exist yet. A folder chosen with DIARY_DB_PATH is not made: a typo there
     * should be an error, not a new empty diary.
     */
    fun prepare(dbPath: String) {
        val d = dir
        if (Path.of(dbPath).toAbsolutePath().normalize().parent != d.toAbsolutePath().normalize() || Files.isDirectory(d)) return
        try {
            Files.createDirectories(d.parent)
            Files.createDirectory(d, *OwnerOnly.directoryIn(d.parent))
        } catch (_: java.io.IOException) {
            // Made at the same moment by another command, or it cannot be made: then opening the DB
            // fails with the reason ("directory does not exist").
        }
    }
}
