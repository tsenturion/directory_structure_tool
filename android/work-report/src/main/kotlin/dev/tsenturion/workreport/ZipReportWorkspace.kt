package dev.tsenturion.workreport

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

/** Использует отдельную папку приложения, доступную для записи только его процессам. */
class ZipReportWorkspace(directory: Path) {
    private val workspace = ReportWorkspace(directory, "zip-task-")

    /** Удаляет рабочие каталоги, оставленные прерванным процессом. */
    fun recover(): Int = workspace.recover()

    /** Формирует отчёт по архиву. Входной поток закрывает вызывающая сторона. */
    fun generate(
        source: InputStream,
        limits: ZipReportLimits = ZipReportLimits(),
        checkCancellation: () -> Unit = {},
    ): String = generate(source, WorkArchiveFormat.ZIP, limits, checkCancellation)

    fun generate(
        source: InputStream,
        format: WorkArchiveFormat,
        limits: ZipReportLimits = ZipReportLimits(),
        checkCancellation: () -> Unit = {},
    ): String {
        val budget = ZipBudget(limits, checkCancellation)
        return workspace.run { operation ->
            budget.check()
            generateArchiveReport(source, format, operation, budget)
        }
    }
}

internal class ReportWorkspace(directory: Path, private val prefix: String) {
    private val directory = directory.toAbsolutePath().normalize()

    fun recover(): Int = withLock { removeInterrupted() }

    fun <T> run(action: (Path) -> T): T = withLock {
        removeInterrupted()
        OperationDirectory(Files.createTempDirectory(directory, prefix)).use { action(it.path) }
    }

    private fun removeInterrupted(): Int {
        var count = 0
        Files.newDirectoryStream(directory, "$prefix*").use { entries ->
            for (entry in entries) {
                if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    removeDirectory(entry)
                    count++
                }
            }
        }
        return count
    }

    private fun <T> withLock(action: () -> T): T {
        Files.createDirectories(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("Недоступен рабочий каталог отчётов")
        FileChannel.open(directory.resolve("workspace.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } ?: throw ZipReportException(ZipReportFailure.WORKSPACE_BUSY)
            lock.use { return action() }
        }
    }
}

private class OperationDirectory(val path: Path) : Closeable {
    override fun close() = removeDirectory(path)
}

private fun removeDirectory(root: Path) {
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
            if (error != null) throw error
            Files.delete(dir)
            return FileVisitResult.CONTINUE
        }
    })
}
