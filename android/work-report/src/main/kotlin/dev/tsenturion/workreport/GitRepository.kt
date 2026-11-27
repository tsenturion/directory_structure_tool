package dev.tsenturion.workreport

import java.net.URI
import java.net.URLDecoder

enum class GitProvider { GITHUB, GITLAB, GITVERSE, GITFLIC, SOURCECRAFT, GIT }

data class GitSelection(val branch: String? = null, val path: String = "", val file: Boolean = false) {
    init {
        require(branch == null || branch.split('/').all(::validGitSegment))
        require(path.isEmpty() || path.split('/').all(::validGitSegment))
        require(!file || path.isNotEmpty())
    }
}

@ConsistentCopyVisibility
data class GitRepository internal constructor(
    val provider: GitProvider,
    val cloneUri: URI,
    val name: String,
    val candidates: List<GitSelection>,
    val contextOnly: Boolean = false,
) {
    fun withSelection(selection: GitSelection): GitRepository = copy(candidates = listOf(selection), contextOnly = false)

    fun resolve(branches: Set<String>): GitSelection = candidates.firstOrNull { it.branch == null || it.branch in branches }
        ?: throw GitReportException(GitReportFailure.BRANCH_NOT_FOUND)
}

private val contextMarkers = setOf("commit", "commits", "merge_requests", "pull", "pulls", "merge-requests")

/** Выделяет адрес Git-транспорта и возможные границы между веткой и путём. */
fun parseGitRepository(address: String): GitRepository? = parseGitRepository(address, allowBareEndpoint = false)

internal fun parseGitRepository(address: String, allowBareEndpoint: Boolean): GitRepository? {
    if (address.length > 2_048) return null
    val uri = try {
        URI(address.trim())
    } catch (_: java.net.URISyntaxException) {
        return null
    }
    val inputHost = uri.host?.lowercase() ?: return null
    val host = inputHost.removePrefix("www.")
    if (!uri.scheme.equals("https", ignoreCase = true) ||
        (uri.rawUserInfo != null && !(host == "git.sourcecraft.dev" && uri.rawUserInfo == "git"))
    ) return null
    val parts = uri.rawPath.orEmpty().trim('/').split('/').filter(String::isNotEmpty).map { decode(it, path = true) }
    val provider = when (host) {
        "github.com" -> GitProvider.GITHUB
        "gitlab.com" -> GitProvider.GITLAB
        "gitverse.ru" -> GitProvider.GITVERSE
        "gitflic.ru" -> GitProvider.GITFLIC
        "sourcecraft.dev", "git.sourcecraft.dev" -> GitProvider.SOURCECRAFT
        else -> GitProvider.GIT
    }
    val split = when (provider) {
        GitProvider.GITLAB -> parts.indexOf("-").takeIf { it >= 0 } ?: parts.size
        GitProvider.GITFLIC -> if (parts.firstOrNull() == "project") 3 else 2
        GitProvider.GIT -> parts.size
        else -> 2
    }
    if (parts.size < split) return null
    var repository = parts.take(split)
    if (provider == GitProvider.GITFLIC && repository.firstOrNull() != "project") repository = listOf("project") + repository
    val slug = repository.lastOrNull() ?: return null
    val hasSuffix = slug.endsWith(".git", ignoreCase = true)
    if (repository.any { !validGitSegment(it) } ||
        provider == GitProvider.GIT && !hasSuffix && (!allowBareEndpoint || uri.rawQuery != null || uri.rawFragment != null) ||
        provider != GitProvider.GIT && repository.size < 2
    ) return null
    val name = if (hasSuffix) slug.dropLast(4) else slug
    if (!validGitSegment(name)) return null
    val web = parts.drop(split + if (parts.getOrNull(split) == "-" && provider == GitProvider.GITLAB) 1 else 0)
    val marker = web.firstOrNull()
    val query = if (provider == GitProvider.GITFLIC) uri.rawQuery.orEmpty().split('&').associate {
        decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
    } else emptyMap()
    val candidates = when {
        provider == GitProvider.GITFLIC && marker in setOf("blob", "file", "tree") && "branch" in query -> {
            val branch = query.getValue("branch")
            val file = marker == "blob" || marker == "file"
            val path = (query["file"] ?: query["path"]).orEmpty().trim('/')
            if (!branch.split('/').all(::validGitSegment) ||
                path.isNotEmpty() && !path.split('/').all(::validGitSegment) ||
                file && path.isEmpty()
            ) return null
            listOf(GitSelection(branch, path, file))
        }
        marker in setOf("tree", "blob", "src", "content") -> pathSelections(web.drop(1), marker == "blob")
        marker == null || marker in contextMarkers || marker in setOf("branches", "issues", "releases", "tags") -> listOf(GitSelection())
        else -> return null
    }
    if (candidates.isEmpty()) return null
    val cloneHost = when (provider) {
        GitProvider.SOURCECRAFT -> "git.sourcecraft.dev"
        GitProvider.GIT -> inputHost
        else -> host
    }
    val clonePath = "/" + if (provider == GitProvider.GIT) repository.joinToString("/")
        else repository.dropLast(1).plus("$name.git").joinToString("/")
    val clone = URI("https", null, cloneHost, uri.port, clonePath, null, null)
    return GitRepository(provider, clone, name, candidates, marker in contextMarkers)
}

private fun pathSelections(parts: List<String>, file: Boolean): List<GitSelection> {
    if (parts.isEmpty() || parts.size > 65) return emptyList()
    if (parts.drop(1).any { !validGitSegment(it) } || !parts.first().split('/').all(::validGitSegment)) return emptyList()
    val last = if (file) parts.lastIndex else parts.size
    val longest = if ('/' in parts.first()) minOf(last, 1) else last
    return (longest downTo 1).map { count ->
        GitSelection(parts.take(count).joinToString("/"), parts.drop(count).joinToString("/"), file)
    }
}

private fun decode(value: String, path: Boolean = false): String =
    URLDecoder.decode(if (path) value.replace("+", "%2B") else value, Charsets.UTF_8)

private fun validGitSegment(part: String): Boolean = part.isNotEmpty() && part != "." && part != ".." &&
    part.none { it < ' ' || it == '/' || it == '\\' || it == ':' || it == '\u007f' || it == '\uFFFD' }
