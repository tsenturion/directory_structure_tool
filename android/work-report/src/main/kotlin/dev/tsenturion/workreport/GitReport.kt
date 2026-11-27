package dev.tsenturion.workreport

import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

enum class GitReportFailure {
    INVALID_URL, ACCESS_REQUIRED, NOT_FOUND, NETWORK, CERTIFICATE, DOWNLOAD_LIMIT, SNAPSHOT_LIMIT,
    TIME_LIMIT, INVALID_REPOSITORY, UNSAFE_TREE, BUSY, UNAVAILABLE, BRANCH_NOT_FOUND, PATH_NOT_FOUND,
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
    ): GitReport = generate(
        parseGitRepository(url, allowBareEndpoint = true) ?: throw GitReportException(GitReportFailure.INVALID_URL),
        transport, maxDownloadBytes, checkCancellation = checkCancellation,
    )

    fun listBranches(
        repository: GitRepository,
        transport: GitHttpsTransport,
        maxDownloadBytes: Long,
        consumed: (Int) -> Unit,
        checkCancellation: () -> Unit,
    ): Set<String> = reportErrors {
        val budget = ZipBudget(ZipReportLimits(maxDurationMillis = 30_000), checkCancellation)
        GitExchange(repository.cloneUri, transport, maxDownloadBytes, budget, consumed).useExchange {
            branches(repository)
        }
    }

    fun generate(
        repository: GitRepository,
        transport: GitHttpsTransport,
        maxDownloadBytes: Long = 16L * 1024 * 1024,
        consumed: (Int) -> Unit = {},
        checkCancellation: () -> Unit = {},
    ): GitReport {
        require(maxDownloadBytes > 0)
        val budget = ZipBudget(ZipReportLimits(maxDurationMillis = 30_000), checkCancellation)
        return reportErrors {
            workspace.run { task ->
                budget.check()
                val root = Files.createDirectory(task.resolve("tree"))
                val database = Files.createDirectory(task.resolve("repository"))
                val exchange = GitExchange(repository.cloneUri, transport, maxDownloadBytes, budget, consumed, ArchiveExtraction(root, budget))
                val revision = exchange.useExchange {
                    val selection = repository.candidates.singleOrNull() ?: repository.resolve(branches(repository))
                    checked(NativeGit.snapshot(
                        database.toString(), repository.cloneUri.toASCIIString(),
                        selection.branch?.encodeToByteArray(), selection.path.encodeToByteArray(), selection.file, this,
                    ))
                }
                GitReport(revision, generateBoundedDirectoryReport(root, budget))
            }
        }
    }

    private inline fun <T> reportErrors(action: () -> T): T = try {
        action()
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

private class GitExchange(
    private val repository: URI,
    private val transport: GitHttpsTransport,
    private val maxDownloadBytes: Long,
    private val budget: ZipBudget,
    private val consumed: (Int) -> Unit,
    private val extraction: ArchiveExtraction? = null,
) {
    var failure: Exception? = null
        private set
    private var response: InputStream? = null
    private var received = 0L
    private var entries = 0
    private var file: Path? = null

    fun <T> checked(value: T?): T {
        failure?.let { throw it }
        return value ?: throw GitReportException(GitReportFailure.INVALID_REPOSITORY)
    }

    fun branches(repository: GitRepository): Set<String> = checked(NativeGit.branches(repository.cloneUri.toASCIIString(), this))
        .mapTo(mutableSetOf()) { it.decodeToString() }

    fun open(uploadRequest: ByteArray?): Boolean = guard(false) {
        close()
        if (failure != null) return@guard false
        response = transport.open(repository, uploadRequest)
        true
    }

    fun read(buffer: ByteArray, length: Int): Int = guard(-2) {
        val remaining = maxDownloadBytes - received
        val count = checkNotNull(response).read(buffer, 0, if (remaining < length) remaining.toInt() + 1 else length)
        if (count > 0) consumed(count)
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
        val output = checkNotNull(extraction)
        val target = output.preparePath(name, directory = kind == 1, ignoreFileNamedLikeDirectory = false) ?: return@guard 0
        if (kind == 2) {
            output.checkFileSize(target, size)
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
        checkNotNull(extraction).writeFile(checkNotNull(file), size, input)
        file = null
        true
    }

    fun nativeFailure(code: Int) {
        if (failure != null) return
        failure = GitReportException(when (code) {
            1 -> GitReportFailure.SNAPSHOT_LIMIT
            2 -> GitReportFailure.UNSAFE_TREE
            3 -> GitReportFailure.BRANCH_NOT_FOUND
            4 -> GitReportFailure.PATH_NOT_FOUND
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

private inline fun <T> GitExchange.useExchange(action: GitExchange.() -> T): T {
    val result = try {
        action()
    } finally {
        close()
    }
    return checked(result)
}

private object NativeGit {
    init {
        System.loadLibrary("neto_git")
    }

    external fun branches(address: String, exchange: GitExchange): Array<ByteArray>?
    external fun snapshot(directory: String, address: String, branch: ByteArray?, path: ByteArray, file: Boolean, exchange: GitExchange): String?
    external fun readBlob(handle: Long, position: Long, buffer: ByteArray, offset: Int, count: Int)
}
