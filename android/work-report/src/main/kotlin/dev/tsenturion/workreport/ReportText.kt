package dev.tsenturion.workreport

import java.io.BufferedReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

private const val BINARY_SAMPLE_SIZE = 4096
internal typealias ReportLine = (indent: String, text: String) -> Unit

internal fun String.sanitizeReportText(): String = filter {
    it in "\t\n\r" || it in ' '..'~' || it >= '\u00a0'
}

internal fun Char.isReportWhitespace(): Boolean = isWhitespace() || this == '\u0085'

internal fun writeFileContent(name: String, indent: String, reader: BufferedReader, writeLine: ReportLine) {
    writeLine(indent, "[Содержимое файла: $name]")
    reader.lineSequence().forEach { line ->
        writeLine(indent, line.trimEnd(Char::isReportWhitespace).sanitizeReportText())
    }
}

internal fun readTreeFile(path: Path): String? = Files.newInputStream(path).use { source ->
    val sample = source.readNBytes(BINARY_SAMPLE_SIZE)
    val utf16 = when {
        sample.startsWithBytes(0xff, 0xfe) -> Charsets.UTF_16LE
        sample.startsWithBytes(0xfe, 0xff) -> Charsets.UTF_16BE
        else -> null
    }
    if (utf16 == null && sample.seemsBinary()) return@use null

    val bytes = sample + source.readAllBytes()
    if (utf16 != null) {
        val text = try {
            decode(bytes, utf16, offset = 2)
        } catch (invalid: CharacterCodingException) {
            if (sample.seemsBinary()) return@use null
            throw invalid
        }
        return@use text.takeUnless { '\u0000' in it }
    }

    val offset = if (sample.startsWithBytes(0xef, 0xbb, 0xbf)) 3 else 0
    try {
        decode(bytes, Charsets.UTF_8, offset)
    } catch (_: CharacterCodingException) {
        decode(bytes, Charset.forName("windows-1251"))
    }
}

private fun decode(bytes: ByteArray, charset: Charset, offset: Int = 0): String =
    charset.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()

private fun ByteArray.startsWithBytes(vararg prefix: Int): Boolean =
    size >= prefix.size && prefix.indices.all { this[it].toInt() and 0xff == prefix[it] }

private fun ByteArray.seemsBinary(): Boolean = contains(0.toByte()) || count {
    val byte = it.toInt() and 0xff
    byte < 32 && byte != 9 && byte != 10 && byte != 13
} * 5 > size
