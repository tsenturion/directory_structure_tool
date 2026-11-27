package dev.tsenturion.workreport

import java.io.InputStream
import java.io.InputStreamReader

/** Формирует отчёт об одном текстовом файле UTF-8. Поток закрывает вызывающая сторона. */
fun generateSingleFileReport(fileName: String, source: InputStream): String {
    require(fileName.none { it == '/' || it == '\\' || it == '\n' || it == '\r' })
    val name = fileName.sanitizeReportText()
    require(name.isNotBlank() && name != "." && name != "..")

    val reader = InputStreamReader(source, Charsets.UTF_8.newDecoder()).buffered()
    reader.mark(1)
    if (reader.read() != '\uFEFF'.code) reader.reset()

    return buildString {
        appendLine("- $name")
        writeFileContent(name, "    ", reader) { indent, line -> append(indent).appendLine(line) }
    }
}
