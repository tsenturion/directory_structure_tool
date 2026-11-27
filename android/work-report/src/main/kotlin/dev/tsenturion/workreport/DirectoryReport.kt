package dev.tsenturion.workreport

import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Locale

internal val ignoredDirs = setOf(
    ".git", "bin", "__pycache__", ".idea", ".pytest_cache", ".venv", "node_modules", "l", "obj",
    "dist", "rag_data_prep.egg-info", "data", "mlruns", "artifacts", ".ruff_cache", ".hypothesis",
)
private val ignoredFiles = setOf(
    "package-lock.json", "uv.lock", ".DS_Store", ".directory_structure_state.json",
    "00-network-check.yaml", "k8s_full_cleanup.yaml",
)

/** Строит отчёт по локальному каталогу в порядке и формате настольной утилиты. */
fun generateDirectoryReport(root: Path): String = buildString {
    writeDirectoryReport(root, checkProgress = {}) { indent, line -> append(indent).appendLine(line) }
}

internal fun writeDirectoryReport(
    root: Path, checkProgress: () -> Unit, inheritParentRules: Boolean = true, writeLine: ReportLine,
) {
    val directory = root.toAbsolutePath().normalize()
    require(!Files.isSymbolicLink(directory)) { "Для отчёта нужен обычный каталог" }
    val gitRoot = if (inheritParentRules) generateSequence(directory) { it.parent }
        .firstOrNull { Files.exists(it.resolve(".git"), NOFOLLOW_LINKS) } ?: directory else directory
    val parentScopes = generateSequence(directory.parent) { it.parent }
        .takeWhile { directory != gitRoot && it.startsWith(gitRoot) }.toList().asReversed()
        .mapNotNull { IgnoreScope.load(it, checkProgress) }
    writeDirectory(directory, "", parentScopes, checkProgress, writeLine)
}

private fun writeDirectory(
    directory: Path, indent: String, inherited: List<IgnoreScope>, checkProgress: () -> Unit, writeLine: ReportLine,
) {
    checkProgress()
    val scopes = IgnoreScope.load(directory, checkProgress)?.let { inherited + it } ?: inherited
    val folders = mutableListOf<Path>()
    val files = mutableListOf<Path>()
    try {
        Files.newDirectoryStream(directory).use { entries ->
            for (path in entries) {
                checkProgress()
                val name = path.fileName.toString()
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    if (name !in ignoredDirs && !scopes.excludes(path, true, checkProgress)) folders.add(path)
                } else if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    if (!ignoresFile(name) && !scopes.excludes(path, false, checkProgress)) files.add(path)
                }
            }
        }
    } catch (_: NoSuchFileException) {
        writeLine(indent, "[Папка не найдена]: $directory")
        return
    } catch (_: AccessDeniedException) {
        writeLine(indent, "[Ошибка доступа]: $directory")
        return
    }

    val childIndent = "$indent    "
    for (path in folders.sortedForReport()) {
        val name = path.fileName.toString().sanitizeReportText()
        writeLine(indent, "[Папка] $name/")
        writeDirectory(path, childIndent, scopes, checkProgress, writeLine)
    }
    for (path in files.sortedForReport()) {
        val name = path.fileName.toString()
        checkProgress()
        val displayName = name.sanitizeReportText()
        writeLine(indent, "- $displayName")
        if (!name.startsWith("._") && path.none { it.toString() == "__MACOSX" }) {
            writeTreeFile(path, displayName, childIndent, checkProgress, writeLine)
        }
    }
}

private fun writeTreeFile(path: Path, name: String, indent: String, checkProgress: () -> Unit, writeLine: ReportLine) {
    val text = try {
        readTreeFile(path) ?: return
    } catch (error: IOException) {
        val description = if (error is CharacterCodingException) "не удалось декодировать текст" else "файл недоступен"
        writeLine(indent, "[Содержимое файла: $name]")
        writeLine(indent, "[Ошибка чтения файла: $description]")
        return
    }
    checkProgress()
    text.reader().buffered().use { writeFileContent(name, indent, it, writeLine) }
}

private fun ignoresFile(name: String): Boolean = name in ignoredFiles ||
    name.endsWith(".user") && name.dropLast(5).any { it != '.' }

private fun List<IgnoreScope>.excludes(path: Path, isDirectory: Boolean, checkProgress: () -> Unit): Boolean =
    asReversed().firstNotNullOfOrNull { it.excludes(path, isDirectory, checkProgress) } ?: false

private fun List<Path>.sortedForReport(): List<Path> = map { it to it.fileName.toString().foldReportName() }
    .sortedWith { left, right -> compareCodePoints(left.second, right.second) }
    .map { it.first }

internal fun String.foldReportName(): String = buildString {
    this@foldReportName.codePoints().forEachOrdered { code ->
        // Python casefold приводит чероки к верхнему регистру и сохраняет турецкую ı.
        when (code) {
            0x131, in 0x13a0..0x13f5 -> appendCodePoint(code)
            in 0x13f8..0x13fd -> appendCodePoint(code - 8)
            in 0xab70..0xabbf -> appendCodePoint(code - 0xab70 + 0x13a0)
            0x1e9e -> append("ss")
            else -> append(String(Character.toChars(code)).uppercase(Locale.ROOT).lowercase(Locale.ROOT))
        }
    }
}

private fun compareCodePoints(left: String, right: String): Int {
    val a = left.codePoints().iterator()
    val b = right.codePoints().iterator()
    while (a.hasNext() && b.hasNext()) {
        val difference = a.nextInt().compareTo(b.nextInt())
        if (difference != 0) return difference
    }
    return a.hasNext().compareTo(b.hasNext())
}
