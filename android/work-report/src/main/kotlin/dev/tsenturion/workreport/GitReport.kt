package dev.tsenturion.workreport

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

enum class GitReportFailure {
    INVALID_URL, ACCESS_REQUIRED, NOT_FOUND, NETWORK, CERTIFICATE, DOWNLOAD_LIMIT, SNAPSHOT_LIMIT,
    TIME_LIMIT, INVALID_REPOSITORY, UNSAFE_TREE, BUSY, UNAVAILABLE,
}

class GitReportException(val failure: GitReportFailure, cause: Throwable? = null) : IOException(cause)

data class GitReport(val revision: String, val text: String)

/** Открывает ответ HTTPS Git. Пустой запрос означает объявление ссылок репозитория. */
fun interface GitHttpsTransport {
    fun open(repository: URI, uploadRequest: ByteArray?): InputStream
}

class GitReportWorkspace(directory: Path) {
    private val workspace = ReportWorkspace(directory, "git-task-")

    fun recover(): Int = workspace.recover()

    fun generate(
        url: String,
        transport: GitHttpsTransport,
        maxDownloadBytes: Long = 16L * 1024 * 1024,
        checkCancellation: () -> Unit = {},
    ): GitReport {
        require(maxDownloadBytes > 0)
        val repository = parseRepository(url)
        val budget = ZipBudget(ZipReportLimits(maxDurationMillis = 30_000), checkCancellation)
        try {
            return workspace.run { task ->
                budget.check()
                val root = Files.createDirectory(task.resolve("tree"))
                val database = Files.createDirectory(task.resolve("repository"))
                val exchange = GitExchange(repository, transport, maxDownloadBytes, budget, ArchiveExtraction(root, budget))
                val revision = try {
                    NativeGit.snapshot(database.toString(), repository.toASCIIString(), exchange)
                } finally {
                    exchange.close()
                }
                exchange.failure?.let { throw it }
                if (revision == null) throw GitReportException(GitReportFailure.INVALID_REPOSITORY)
                GitReport(revision, generateBoundedDirectoryReport(root, budget))
            }
        } catch (error: ZipReportException) {
            val failure = when (error.failure) {
                ZipReportFailure.DURATION -> GitReportFailure.TIME_LIMIT
                ZipReportFailure.WORKSPACE_BUSY -> GitReportFailure.BUSY
                ZipReportFailure.UNSAFE_PATH -> GitReportFailure.UNSAFE_TREE
                ZipReportFailure.ENTRY_COUNT, ZipReportFailure.EXPANDED_SIZE, ZipReportFailure.ENTRY_STRUCTURE,
                ZipReportFailure.REPORT_SIZE -> GitReportFailure.SNAPSHOT_LIMIT
                else -> GitReportFailure.INVALID_REPOSITORY
            }
            throw GitReportException(failure, error)
        } catch (error: LinkageError) {
            throw GitReportException(GitReportFailure.UNAVAILABLE, error)
        }
    }

    private fun parseRepository(value: String): URI {
        val url = try {
            URI(value.trim().trimEnd('/'))
        } catch (error: java.net.URISyntaxException) {
            throw GitReportException(GitReportFailure.INVALID_URL, error)
        }
        if (!url.scheme.equals("https", ignoreCase = true) || url.host == null || url.rawUserInfo != null ||
            url.rawQuery != null || url.rawFragment != null || url.rawPath.isNullOrBlank() ||
            url.rawPath == "/" || url.rawPath != url.normalize().rawPath || url.toASCIIString().length > 2_048
        ) throw GitReportException(GitReportFailure.INVALID_URL)
        return url
    }
}

private class GitExchange(
    private val repository: URI,
    private val transport: GitHttpsTransport,
    private val maxDownloadBytes: Long,
    private val budget: ZipBudget,
    private val extraction: ArchiveExtraction,
) {
    var failure: Exception? = null
        private set
    private var response: InputStream? = null
    private var received = 0L
    private var entries = 0
    private var file: Path? = null

    fun open(uploadRequest: ByteArray?): Boolean = guard(false) {
        close()
        if (failure != null) return@guard false
        response = transport.open(repository, uploadRequest)
        true
    }

    fun read(buffer: ByteArray, length: Int): Int = guard(-2) {
        val remaining = maxDownloadBytes - received
        val count = checkNotNull(response).read(buffer, 0, if (remaining < length) remaining.toInt() + 1 else length)
        if (count > remaining) throw GitReportException(GitReportFailure.DOWNLOAD_LIMIT)
        if (count > 0) received += count
        budget.check()
        count
    }

    fun close() {
        val input = response
        response = null
        try {
            input?.close()
        } catch (error: Exception) {
            if (failure == null) failure = error
        }
    }

    fun progress(): Boolean = guard(false) { true }

    fun prepare(path: ByteArray, kind: Int, size: Long): Int = guard(-1) {
        if (++entries > budget.limits.maxEntries) throw GitReportException(GitReportFailure.SNAPSHOT_LIMIT)
        // Снимок содержит обычные файлы и папки. Ссылки и подмодули не материализуются.
        if (kind == 0) return@guard 0
        val name = try {
            path.decodeToString(throwOnInvalidSequence = true)
        } catch (error: java.nio.charset.CharacterCodingException) {
            throw GitReportException(GitReportFailure.UNSAFE_TREE, error)
        }
        val target = extraction.preparePath(name, directory = kind == 1) ?: return@guard 0
        if (kind == 2) {
            extraction.checkFileSize(target, size)
            file = target
        }
        1
    }

    fun writeBlob(handle: Long, size: Long): Boolean = guard(false) {
        var position = 0L
        val input = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (position == size) return -1
                val count = minOf(length.toLong(), size - position).toInt()
                NativeGit.readBlob(handle, position, buffer, offset, count)
                position += count
                return count
            }
        }
        extraction.writeFile(checkNotNull(file), size, input)
        file = null
        true
    }

    fun nativeFailure(code: Int) {
        if (failure != null) return
        failure = GitReportException(when (code) {
            1 -> GitReportFailure.SNAPSHOT_LIMIT
            2 -> GitReportFailure.UNSAFE_TREE
            else -> GitReportFailure.INVALID_REPOSITORY
        })
    }

    private inline fun <T> guard(onFailure: T, action: () -> T): T {
        if (failure != null) return onFailure
        return try {
            budget.check()
            action()
        } catch (error: Exception) {
            failure = error
            onFailure
        }
    }
}

private object NativeGit {
    init {
        System.loadLibrary("neto_git")
    }

    external fun snapshot(directory: String, address: String, exchange: GitExchange): String?
    external fun readBlob(handle: Long, position: Long, buffer: ByteArray, offset: Int, count: Int)
}
