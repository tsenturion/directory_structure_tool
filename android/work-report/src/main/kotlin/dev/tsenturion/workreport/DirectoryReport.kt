package dev.tsenturion.workreport

import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Locale

private val ignoredDirs = setOf(
    ".git", "bin", "__pycache__", ".idea", ".pytest_cache", ".venv", "node_modules", "l", "obj",
    "dist", "rag_data_prep.egg-info", "data", "mlruns", "artifacts", ".ruff_cache", ".hypothesis",
)
private val ignoredFiles = setOf(
    "package-lock.json", "uv.lock", ".DS_Store", ".directory_structure_state.json",
    "00-network-check.yaml", "k8s_full_cleanup.yaml",
)

/** Строит отчёт по локальному каталогу в порядке и формате настольной утилиты. */
fun generateDirectoryReport(root: Path): String {
    val directory = root.toAbsolutePath().normalize()
    require(!Files.isSymbolicLink(directory)) { "Для отчёта нужен обычный каталог" }
    val gitRoot = generateSequence(directory) { it.parent }
        .firstOrNull { Files.exists(it.resolve(".git"), NOFOLLOW_LINKS) } ?: directory
    val parentScopes = generateSequence(directory.parent) { it.parent }
        .takeWhile { directory != gitRoot && it.startsWith(gitRoot) }.toList().asReversed()
        .mapNotNull(IgnoreScope::load)
    return buildString { appendDirectory(directory, "", parentScopes) }
}

private fun StringBuilder.appendDirectory(directory: Path, indent: String, inherited: List<IgnoreScope>) {
    val scopes = IgnoreScope.load(directory)?.let { inherited + it } ?: inherited
    val folders = mutableListOf<Path>()
    val files = mutableListOf<Path>()
    try {
        Files.newDirectoryStream(directory).use { entries ->
            for (path in entries) {
                val name = path.fileName.toString()
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    if (name !in ignoredDirs && !scopes.excludes(path, isDirectory = true)) folders.add(path)
                } else if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    if (!ignoresFile(name) && !scopes.excludes(path, isDirectory = false)) files.add(path)
                }
            }
        }
    } catch (_: NoSuchFileException) {
        append(indent).appendLine("[Папка не найдена]: $directory")
        return
    } catch (_: AccessDeniedException) {
        append(indent).appendLine("[Ошибка доступа]: $directory")
        return
    }

    val childIndent = "$indent    "
    for (path in folders.sortedForReport()) {
        val name = path.fileName.toString().sanitizeReportText()
        append(indent).appendLine("[Папка] $name/")
        appendDirectory(path, childIndent, scopes)
    }
    for (path in files.sortedForReport()) {
        val name = path.fileName.toString()
        append(indent).appendLine("- ${name.sanitizeReportText()}")
        if (!name.startsWith("._") && path.none { it.toString() == "__MACOSX" }) {
            appendTreeFile(path, name.sanitizeReportText(), childIndent)
        }
    }
}

private fun StringBuilder.appendTreeFile(path: Path, name: String, indent: String) {
    try {
        val text = readTreeFile(path) ?: return
        text.reader().buffered().use { appendFileContent(name, indent, it) }
    } catch (error: IOException) {
        val description = if (error is CharacterCodingException) "не удалось декодировать текст" else "файл недоступен"
        append(indent).appendLine("[Содержимое файла: $name]")
        append(indent).appendLine("[Ошибка чтения файла: $description]")
    }
}

private fun ignoresFile(name: String): Boolean = name in ignoredFiles ||
    name.endsWith(".user") && name.dropLast(5).any { it != '.' }

private fun List<IgnoreScope>.excludes(path: Path, isDirectory: Boolean): Boolean =
    asReversed().firstNotNullOfOrNull { it.excludes(path, isDirectory) } ?: false

private fun List<Path>.sortedForReport(): List<Path> = map { it to it.fileName.toString().foldName() }
    .sortedWith { left, right -> compareCodePoints(left.second, right.second) }
    .map { it.first }

private fun String.foldName(): String = buildString {
    this@foldName.codePoints().forEachOrdered { code ->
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
