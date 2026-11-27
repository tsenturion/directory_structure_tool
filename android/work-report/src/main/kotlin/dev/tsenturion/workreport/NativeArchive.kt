package dev.tsenturion.workreport

import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path

private val rarPrefix = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07)
private val sevenZipSignature = byteArrayOf(0x37, 0x7a, 0xbc.toByte(), 0xaf.toByte(), 0x27, 0x1c)

internal fun extractNativeArchive(path: Path, format: WorkArchiveFormat, extraction: ArchiveExtraction, budget: ZipBudget) {
    val signature = Files.newInputStream(path).use { it.readNBytes(8) }
    val prefix = if (format == WorkArchiveFormat.RAR) rarPrefix else sevenZipSignature
    if (signature.size < prefix.size) throw ZipReportException(ZipReportFailure.INVALID_ARCHIVE)
    if (!signature.copyOf(prefix.size).contentEquals(prefix)) {
        throw ZipReportException(ZipReportFailure.UNSUPPORTED_FORMAT)
    }
    if (format == WorkArchiveFormat.RAR && signature.size > prefix.size && signature[prefix.size].toInt() !in 0..1) {
        throw ZipReportException(ZipReportFailure.UNSUPPORTED_FORMAT)
    }
    try {
        budget.check()
        val handle = NativeArchive.open(path.toString().encodeToByteArray(), format == WorkArchiveFormat.RAR)
        try {
            var entries = 0
            val input = NativeEntryInput(handle)
            while (true) {
                budget.check()
                val entry = NativeArchive.next(handle) ?: break
                budget.check()
                if (++entries > budget.limits.maxEntries) throw ZipReportException(ZipReportFailure.ENTRY_COUNT)
                val name = try {
                    entry.path.decodeToString(throwOnInvalidSequence = true)
                } catch (error: CharacterCodingException) {
                    throw ZipReportException(ZipReportFailure.UNSAFE_PATH, error)
                }
                val target = extraction.filePath(name, entry.directory)
                if (!entry.directory) extraction.writeFile(target, entry.size, input)
            }
        } finally {
            NativeArchive.close(handle)
        }
    } catch (error: NativeArchiveError) {
        val failure = when (error.code) {
            1 -> ZipReportFailure.PASSWORD_REQUIRED
            2 -> ZipReportFailure.UNSUPPORTED_FORMAT
            3 -> ZipReportFailure.UNSAFE_PATH
            4 -> ZipReportFailure.EXPANDED_SIZE
            else -> ZipReportFailure.INVALID_ARCHIVE
        }
        throw ZipReportException(failure, error)
    } catch (error: LinkageError) {
        throw ZipReportException(ZipReportFailure.DECODER_UNAVAILABLE, error)
    }
}

private class NativeEntryInput(private val handle: Long) : InputStream() {
    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        NativeArchive.read(handle, buffer, offset, length)
}

private class NativeArchiveEntry(val path: ByteArray, val size: Long, val directory: Boolean)
private class NativeArchiveError(val code: Int) : Exception()

private object NativeArchive {
    init {
        System.loadLibrary("neto_archive")
    }

    external fun open(path: ByteArray, rar: Boolean): Long
    external fun next(handle: Long): NativeArchiveEntry?
    external fun read(handle: Long, buffer: ByteArray, offset: Int, length: Int): Int
    external fun close(handle: Long)
}
