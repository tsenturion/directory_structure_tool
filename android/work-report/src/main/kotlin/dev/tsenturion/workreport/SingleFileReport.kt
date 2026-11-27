package dev.tsenturion.workreport

import java.io.InputStream
import java.io.InputStreamReader

/** Формирует отчёт об одном текстовом файле UTF-8. Поток закрывает вызывающая сторона. */
fun generateSingleFileReport(fileName: String, source: InputStream): String {
    require(fileName.none { it == '/' || it == '\\' || it == '\n' || it == '\r' })
    val name = fileName.sanitized()
    require(name.isNotBlank() && name != "." && name != "..")

    val reader = InputStreamReader(source, Charsets.UTF_8.newDecoder()).buffered()
    reader.mark(1)
    if (reader.read() != '\uFEFF'.code) reader.reset()

    return buildString {
        appendLine("- $name")
        appendLine("    [Содержимое файла: $name]")
        while (true) {
            val line = reader.readLine() ?: break
            append("    ")
            appendLine(line.trimEnd { it.isWhitespace() || it == '\u0085' }.sanitized())
        }
    }
}

private fun String.sanitized(): String = filter { it == '\t' || it in ' '..'~' || it >= '\u00a0' }
