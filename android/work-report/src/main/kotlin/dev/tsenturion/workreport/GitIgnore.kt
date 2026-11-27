package dev.tsenturion.workreport

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal class IgnoreScope private constructor(private val base: Path, private val rules: List<IgnoreRule>) {
    fun excludes(path: Path, isDirectory: Boolean, checkProgress: () -> Unit): Boolean? {
        val relative = base.relativize(path).map(Path::toString)
        var directoryMatch: Boolean? = null
        for (rule in rules.asReversed()) {
            checkProgress()
            when (rule.matches(relative, isDirectory)) {
                Match.FILE -> return rule.excludes
                Match.DIRECTORY -> if (directoryMatch == null) directoryMatch = rule.excludes
                Match.NONE -> Unit
            }
        }
        return directoryMatch
    }

    companion object {
        fun load(base: Path, checkProgress: () -> Unit): IgnoreScope? {
            val file = base.resolve(".gitignore")
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
            val text = try {
                String(Files.readAllBytes(file), Charsets.UTF_8).removePrefix("\uFEFF")
            } catch (_: IOException) {
                return null
            }
            val rules = text.lineSequence().mapNotNull { line ->
                checkProgress()
                IgnoreRule.parse(line)
            }.toList()
            return if (rules.isEmpty()) null else IgnoreScope(base, rules)
        }
    }
}

private enum class Match { NONE, DIRECTORY, FILE }
private enum class Boundary { ENTRY, DIRECTORY, DESCENDANTS }

private class IgnoreRule(
    val excludes: Boolean,
    // null соответствует ** и поглощает ноль или несколько компонентов пути.
    private val components: List<SegmentGlob?>,
    private val boundary: Boundary,
    private val matchesEveryPath: Boolean,
) {
    fun matches(path: List<String>, isDirectory: Boolean): Match {
        if (matchesEveryPath) return Match.FILE
        if (components.isEmpty()) return if (isDirectory || path.size > 1) Match.DIRECTORY else Match.NONE

        // Храним все достижимые позиции после очередного компонента шаблона.
        var reached = BooleanArray(path.size + 1).apply { this[0] = true }
        for (component in components) {
            if (component == null) {
                val first = reached.indexOfFirst { it }
                if (first < 0) return Match.NONE
                reached.fill(true, fromIndex = first)
            } else {
                val next = BooleanArray(reached.size)
                for (index in path.indices) {
                    if (reached[index] && component.matches(path[index])) next[index + 1] = true
                }
                reached = next
            }
        }

        val directoryMatch = reached.indices.any { index ->
            reached[index] && (index in 1 until path.size || index == path.size && isDirectory)
        }
        return when (boundary) {
            Boundary.DESCENDANTS -> if (directoryMatch) Match.FILE else Match.NONE
            Boundary.DIRECTORY -> if (directoryMatch) Match.DIRECTORY else Match.NONE
            Boundary.ENTRY -> when {
                reached.last() && !isDirectory -> Match.FILE
                directoryMatch -> Match.DIRECTORY
                else -> Match.NONE
            }
        }
    }

    companion object {
        fun parse(line: String): IgnoreRule? {
            val rule = if (line.endsWith("\\ ")) line else line.trimEnd(Char::isReportWhitespace)
            if (rule.isEmpty() || rule.startsWith('#')) return null
            val excludes = !rule.startsWith('!')
            val pattern = if (excludes) rule else rule.substring(1)
            if (pattern.isEmpty() || pattern == "/") return null

            val directory = pattern.endsWith('/')
            val names = pattern.removeSuffix("/").removePrefix("/").split('/')
            val components = mutableListOf<String>()
            if (!pattern.startsWith('/') && names.size == 1) components.add("**")
            for (name in names) {
                if (name != "**" || components.lastOrNull() != "**") components.add(name)
            }
            if (directory && components.lastOrNull() != "**") components.add("**")
            val endsWithRecursive = components.last() == "**"
            val boundary = when {
                directory -> Boundary.DIRECTORY
                endsWithRecursive -> Boundary.DESCENDANTS
                else -> Boundary.ENTRY
            }
            val everyPath = !directory && (components == listOf("**") || components == listOf("**", "*"))
            val namesToMatch = if (endsWithRecursive) components.dropLast(1) else components
            val globs = namesToMatch.map { if (it == "**") null else SegmentGlob.parse(it) ?: return null }
            return IgnoreRule(excludes, globs, boundary, everyPath)
        }
    }
}

private class SegmentGlob(private val symbols: List<GlobSymbol>) {
    fun matches(segment: String): Boolean {
        val text = segment.codePoints().toArray()
        var position = 0
        var symbol = 0
        var lastStar = -1
        var starEnd = 0
        while (position < text.size) {
            val current = symbols.getOrNull(symbol)
            when {
                current === GlobSymbol.Star -> {
                    lastStar = symbol++
                    starEnd = position
                }
                current?.accepts(text[position]) == true -> {
                    symbol++
                    position++
                }
                lastStar >= 0 -> {
                    symbol = lastStar + 1
                    position = ++starEnd
                }
                else -> return false
            }
        }
        return symbols.subList(symbol, symbols.size).all { it === GlobSymbol.Star }
    }

    companion object {
        fun parse(pattern: String): SegmentGlob? {
            val text = pattern.codePoints().toArray()
            val symbols = mutableListOf<GlobSymbol>()
            var index = 0
            while (index < text.size) {
                when (val code = text[index++]) {
                    '\\'.code -> symbols.add(GlobSymbol.Literal(text.getOrNull(index++) ?: return null))
                    '*'.code -> if (symbols.lastOrNull() !== GlobSymbol.Star) symbols.add(GlobSymbol.Star)
                    '?'.code -> symbols.add(GlobSymbol.Any)
                    '['.code -> {
                        val negated = text.getOrNull(index) == '!'.code || text.getOrNull(index) == '^'.code
                        if (negated) index++
                        var end = if (text.getOrNull(index) == ']'.code) index + 1 else index
                        while (end < text.size && text[end] != ']'.code) end++
                        if (end == text.size || end == index) return null
                        val ranges = mutableListOf<IntRange>()
                        while (index < end) {
                            val first = text[index++]
                            val last = if (index + 1 < end && text[index] == '-'.code) {
                                index += 2
                                text[index - 1]
                            } else first
                            if (first > last) return null
                            ranges.add(first..last)
                        }
                        index = end + 1
                        symbols.add(GlobSymbol.Brackets(negated, ranges))
                    }
                    else -> symbols.add(GlobSymbol.Literal(code))
                }
            }
            return SegmentGlob(symbols)
        }
    }
}

private sealed interface GlobSymbol {
    fun accepts(code: Int): Boolean

    data object Star : GlobSymbol {
        override fun accepts(code: Int) = false
    }

    data object Any : GlobSymbol {
        override fun accepts(code: Int) = true
    }

    data class Literal(val value: Int) : GlobSymbol {
        override fun accepts(code: Int) = code == value
    }

    data class Brackets(val negated: Boolean, val ranges: List<IntRange>) : GlobSymbol {
        override fun accepts(code: Int) = ranges.any { code in it } != negated
    }
}
