package dev.tsenturion.workreport

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipFile

data class ZipReportLimits(
    val maxArchiveBytes: Long = 16L * 1024 * 1024,
    val maxExpandedBytes: Long = 32L * 1024 * 1024,
    val maxEntries: Int = 1_000,
    val maxReportBytes: Int = 256 * 1024,
    val maxDurationMillis: Long = 15_000,
) {
    init {
        require(maxArchiveBytes > 0 && maxExpandedBytes > 0 && maxEntries > 0 && maxReportBytes > 0 && maxDurationMillis > 0)
    }
}

enum class ZipReportFailure {
    INVALID_ARCHIVE, UNSAFE_PATH, ARCHIVE_SIZE, EXPANDED_SIZE, ENTRY_COUNT, REPORT_SIZE, DURATION, ENTRY_STRUCTURE, WORKSPACE_BUSY,
    PASSWORD_REQUIRED, UNSUPPORTED_FORMAT, DECODER_UNAVAILABLE,
}

enum class WorkArchiveFormat(val extension: String) {
    ZIP("zip"), RAR("rar"), SEVEN_ZIP("7z");

    companion object {
        fun fromExtension(extension: String): WorkArchiveFormat? =
            entries.firstOrNull { it.extension.equals(extension, ignoreCase = true) }
    }
}

class ZipReportException(val failure: ZipReportFailure, cause: Throwable? = null) : IOException(cause)

private const val MAX_ENTRY_DEPTH = 64
private const val MAX_NAME_LENGTH = 4_096
private const val MAX_IGNORE_BYTES = 64 * 1024L

internal class ZipBudget(val limits: ZipReportLimits, private val checkCancellation: () -> Unit) {
    private val startedAt = System.nanoTime()
    var remainingExpanded: Long = limits.maxExpandedBytes
        private set

    fun check() {
        checkCancellation()
        if (System.nanoTime() - startedAt >= TimeUnit.MILLISECONDS.toNanos(limits.maxDurationMillis)) {
            throw ZipReportException(ZipReportFailure.DURATION)
        }
    }

    fun expand(bytes: Int) {
        remainingExpanded -= bytes
        if (remainingExpanded < 0) throw ZipReportException(ZipReportFailure.EXPANDED_SIZE)
    }
}

internal fun generateArchiveReport(source: InputStream, format: WorkArchiveFormat, operation: Path, budget: ZipBudget): String {
    val archivePath = operation.resolve("source.${format.extension}")
    var compressed = 0L
    Files.newOutputStream(archivePath, CREATE_NEW, WRITE).use { target ->
        source.readChunks(budget) { buffer, count ->
            compressed += count
            if (compressed > budget.limits.maxArchiveBytes) throw ZipReportException(ZipReportFailure.ARCHIVE_SIZE)
            target.write(buffer, 0, count)
        }
    }
    val extracted = Files.createDirectory(operation.resolve("extracted"))
    val extraction = ArchiveExtraction(extracted, budget)
    try {
        when (format) {
            WorkArchiveFormat.ZIP -> extractZip(archivePath, extraction, budget)
            WorkArchiveFormat.RAR, WorkArchiveFormat.SEVEN_ZIP -> extractNativeArchive(archivePath, format, extraction, budget)
        }
    } catch (error: FileAlreadyExistsException) {
        throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE, error)
    }
    val root = Files.newDirectoryStream(extracted).use { files ->
        val entries = files.iterator()
        val first = if (entries.hasNext()) entries.next() else null
        if (first != null && Files.isDirectory(first) && !entries.hasNext()) first else extracted
    }
    return generateBoundedDirectoryReport(root, budget)
}

internal fun generateBoundedDirectoryReport(root: Path, budget: ZipBudget): String =
    buildString {
        var remaining = budget.limits.maxReportBytes
        writeDirectoryReport(root, budget::check, inheritParentRules = false) { indent, line ->
            budget.check()
            val available = remaining - indent.length - 1
            if (line.length > available) throw ZipReportException(ZipReportFailure.REPORT_SIZE)
            val bytes = line.toByteArray(Charsets.UTF_8).size
            if (bytes > available) throw ZipReportException(ZipReportFailure.REPORT_SIZE)
            remaining -= indent.length + bytes + 1
            append(indent).appendLine(line)
        }
        budget.check()
    }

private fun extractZip(archivePath: Path, extraction: ArchiveExtraction, budget: ZipBudget) {
    try {
        // Для имён с флагом UTF-8 ZipFile использует UTF-8, остальные читает как CP437.
        ZipFile(archivePath.toFile(), Charset.forName("IBM437")).use { archive ->
            if (archive.size() > budget.limits.maxEntries) throw ZipReportException(ZipReportFailure.ENTRY_COUNT)
            for (entry in archive.entries()) {
                budget.check()
                val path = extraction.filePath(entry.name, entry.isDirectory || entry.name.endsWith('\\')) ?: continue
                val checksum = CRC32()
                val inputStream = archive.getInputStream(entry) ?: throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE)
                inputStream.use { input ->
                    extraction.writeFile(path, entry.size, input) { buffer, count ->
                        checksum.update(buffer, 0, count)
                    }
                }
                if (checksum.value != entry.crc) throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE)
            }
        }
    } catch (error: ZipException) {
        throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE, error)
    } catch (error: EOFException) {
        throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE, error)
    }
}

internal class ArchiveExtraction(private val root: Path, private val budget: ZipBudget) {
    private val outputEntries = mutableSetOf<Path>()

    fun preparePath(name: String, directory: Boolean, ignoreFileNamedLikeDirectory: Boolean = true): Path? {
        if (name.length > MAX_NAME_LENGTH) throw ZipReportException(ZipReportFailure.ENTRY_STRUCTURE)
        val parts = normalizedParts(name)
        if (parts.size > MAX_ENTRY_DEPTH) throw ZipReportException(ZipReportFailure.ENTRY_STRUCTURE)
        if (parts.isEmpty()) return null
        val directories = if (directory || ignoreFileNamedLikeDirectory) parts else parts.dropLast(1)
        if (directories.any { it.foldReportName() in ignoredDirs }) return null
        val path = try {
            parts.fold(root, Path::resolve).normalize()
        } catch (error: InvalidPathException) {
            throw ZipReportException(ZipReportFailure.UNSAFE_PATH, error)
        }
        if (path == root || !path.startsWith(root)) throw ZipReportException(ZipReportFailure.UNSAFE_PATH)
        // Учитываем папки, созданные по пути к файлу без отдельных записей в архиве.
        var output = path
        while (output != root && outputEntries.add(output)) {
            if (outputEntries.size > budget.limits.maxEntries) throw ZipReportException(ZipReportFailure.ENTRY_COUNT)
            output = output.parent
        }
        if (directory) {
            Files.createDirectories(path)
        } else {
            Files.createDirectories(path.parent)
        }
        return path
    }

    fun filePath(name: String, directory: Boolean): Path? =
        preparePath(name, directory).takeUnless { directory }

    fun checkFileSize(path: Path?, declaredSize: Long) {
        if (declaredSize > budget.remainingExpanded) throw ZipReportException(ZipReportFailure.EXPANDED_SIZE)
        if (path.isIgnoreFile() && declaredSize > MAX_IGNORE_BYTES) throw ZipReportException(ZipReportFailure.ENTRY_STRUCTURE)
    }

    fun writeFile(path: Path?, declaredSize: Long, input: InputStream, onChunk: (ByteArray, Int) -> Unit = { _, _ -> }) {
        checkFileSize(path, declaredSize)
        val isIgnoreFile = path.isIgnoreFile()
        var size = 0L
        val output = path?.let { Files.newOutputStream(it, CREATE_NEW, WRITE) }
        output.use { target ->
            input.readChunks(budget) { buffer, count ->
                budget.expand(count)
                size += count
                if (isIgnoreFile && size > MAX_IGNORE_BYTES) throw ZipReportException(ZipReportFailure.ENTRY_STRUCTURE)
                onChunk(buffer, count)
                target?.write(buffer, 0, count)
            }
        }
        if (declaredSize >= 0 && size != declaredSize) throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE)
    }

    private fun Path?.isIgnoreFile(): Boolean = this?.fileName?.toString()?.equals(".gitignore", ignoreCase = true) == true
}

private fun normalizedParts(name: String): List<String> {
    val portable = name.replace('\\', '/')
    if (portable.startsWith('/') || '\u0000' in portable || ':' in portable) {
        throw ZipReportException(ZipReportFailure.UNSAFE_PATH)
    }
    val parts = portable.split('/').filter { it.isNotEmpty() && it != "." }
    if (".." in parts) throw ZipReportException(ZipReportFailure.UNSAFE_PATH)
    return parts
}

private inline fun InputStream.readChunks(budget: ZipBudget, consume: (ByteArray, Int) -> Unit) {
    val buffer = ByteArray(8 * 1024)
    while (true) {
        budget.check()
        val count = read(buffer)
        budget.check()
        if (count < 0) return
        consume(buffer, count)
    }
}
