package top.mcfpp.lsp

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

internal data class MCFPPCompilerArchive(
    val path: Path,
    val modified: FileTime,
    val size: Long,
    val fileKey: Any?,
) {
    companion object {
        fun configured(): Boolean = !System.getProperty("mcfpp.stdlib.jar").isNullOrBlank()

        fun current(): MCFPPCompilerArchive? = runCatching {
            if (!configured()) return null
            val path = Path.of(System.getProperty("mcfpp.stdlib.jar").trim()).toAbsolutePath().normalize()
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
            MCFPPCompilerArchive(path, attributes.lastModifiedTime(), attributes.size(), attributes.fileKey())
        }.getOrNull()
    }
}
