package dev.tsenturion.workreport

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ZipReportTest {
    @Rule @JvmField
    val temporary = TemporaryFolder()

    @Test
    fun matchesPythonReportAndPreservesNames() {
        val dir = workspaceDir()
        val expected = requireNotNull(javaClass.getResource("/fixtures/zip.expected.txt")).readText()
        val resource = requireNotNull(javaClass.getResourceAsStream("/fixtures/report-sample.zip"))
        val actual = resource.use { ZipReportWorkspace(dir).generate(it) }
        assertEquals(expected, actual)
        assertNoOperations(dir)
    }

    @Test
    fun keepsSeveralRootDirectoriesAndReadsOriginalCp437Name() {
        val dir = workspaceDir()
        val input = zip(Triple("a/café.txt", "premier", false), Triple("b/.env.example", "ok", false),
            charset = Charset.forName("IBM437"))
        val actual = ZipReportWorkspace(dir).generate(input.inputStream())
        assertTrue(actual.startsWith("[Папка] a/\n    - café.txt\n"))
        assertTrue("[Папка] b/\n    - .env.example\n" in actual)
        assertNoOperations(dir)
    }

    @Test
    fun rejectsTruncatedZipAndDetectsCorruptedStoredData() {
        val dir = workspaceDir()
        val payload = "данные для проверки CRC"
        val intact = zip(Triple("main.txt", payload, true))
        assertFailure(dir, intact.copyOf(intact.size - 9), ZipReportFailure.INVALID_ARCHIVE)

        val fileBytes = payload.encodeToByteArray()
        val start = (0..intact.size - fileBytes.size).first { offset ->
            fileBytes.indices.all { intact[offset + it] == fileBytes[it] }
        }
        intact[start] = (intact[start].toInt() xor 1).toByte()
        assertFailure(dir, intact, ZipReportFailure.INVALID_ARCHIVE)
    }

    @Test
    fun rejectsUnsafePathsAndDoesNotOverwriteDuplicateNames() {
        val dir = workspaceDir()
        val paths = listOf("../../escape.txt", "folder\\..\\escape.txt", "/absolute.txt", "C:\\escape.txt")
        for (name in paths) assertFailure(dir, zip(Triple(name, "x", false)), ZipReportFailure.UNSAFE_PATH)
        assertFalse(Files.exists(dir.parent.resolve("escape.txt")))
        val duplicate = zip(Triple("file.txt", "первый", false), Triple("./file.txt", "второй", false))
        assertFailure(dir, duplicate, ZipReportFailure.INVALID_ARCHIVE)
    }

    @Test
    fun enforcesArchiveExpandedEntryReportAndTimeLimits() {
        val dir = workspaceDir()
        val simple = zip(Triple("main.txt", "Кириллица", false))
        assertFailure(dir, simple, ZipReportFailure.ARCHIVE_SIZE, ZipReportLimits(maxArchiveBytes = 4))
        assertFailure(dir, simple, ZipReportFailure.EXPANDED_SIZE, ZipReportLimits(maxExpandedBytes = 4))
        val two = zip(Triple("a.txt", "a", false), Triple("b.txt", "b", false))
        assertFailure(dir, two, ZipReportFailure.ENTRY_COUNT, ZipReportLimits(maxEntries = 1))
        val implicitDirs = zip(Triple("a/b/c.txt", "a", false))
        assertFailure(dir, implicitDirs, ZipReportFailure.ENTRY_COUNT, ZipReportLimits(maxEntries = 2))

        val workspace = ZipReportWorkspace(dir)
        val exact = workspace.generate(simple.inputStream()).encodeToByteArray().size
        assertFailure(dir, simple, ZipReportFailure.REPORT_SIZE, ZipReportLimits(maxReportBytes = exact - 1))
        assertEquals(exact, workspace.generate(simple.inputStream(), ZipReportLimits(maxReportBytes = exact)).encodeToByteArray().size)
        val slow = object : ByteArrayInputStream(simple) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                Thread.sleep(20)
                return super.read(buffer, offset, length)
            }
        }
        slow.use {
            assertEquals(ZipReportFailure.DURATION,
                assertFailsWith<ZipReportException> { workspace.generate(it, ZipReportLimits(maxDurationMillis = 5)) }.failure)
        }
        assertNoOperations(dir)
    }

    @Test
    fun cancellationAndRecoveryRemoveOnlyOwnedOperations() {
        val dir = workspaceDir()
        val workspace = ZipReportWorkspace(dir)
        val input = zip(Triple("file.txt", "текст", false))
        input.inputStream().use { source ->
            assertFailsWith<CancellationException> {
                workspace.generate(source, checkCancellation = {
                    Files.newDirectoryStream(dir, "zip-task-*").use { operations ->
                        if (operations.any { Files.exists(it.resolve("extracted/file.txt")) }) {
                            assertEquals(ZipReportFailure.WORKSPACE_BUSY,
                                assertFailsWith<ZipReportException> { ZipReportWorkspace(dir).recover() }.failure)
                            throw CancellationException("Отмена тестовой операции")
                        }
                    }
                })
            }
        }
        assertNoOperations(dir)

        val abandoned = Files.createDirectories(dir.resolve("zip-task-interrupted/extracted"))
        Files.writeString(abandoned.resolve("partial.txt"), "часть")
        val unrelated = Files.createDirectory(dir.resolve("unrelated"))
        assertEquals(1, ZipReportWorkspace(dir).recover())
        assertFalse(Files.exists(abandoned))
        assertTrue(Files.isDirectory(unrelated))
        assertNoOperations(dir)
    }

    private fun workspaceDir(): Path = temporary.newFolder().toPath().resolve("workspace")

    private fun assertFailure(
        dir: Path, bytes: ByteArray, reason: ZipReportFailure, limits: ZipReportLimits = ZipReportLimits(),
    ) {
        bytes.inputStream().use { source ->
            assertEquals(reason, assertFailsWith<ZipReportException> { ZipReportWorkspace(dir).generate(source, limits) }.failure)
        }
        assertNoOperations(dir)
    }

    private fun assertNoOperations(dir: Path) {
        Files.newDirectoryStream(dir, "zip-task-*").use { assertFalse(it.iterator().hasNext()) }
    }

    private fun zip(vararg files: Triple<String, String, Boolean>, charset: Charset = Charsets.UTF_8): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output, charset).use { archive ->
            for ((name, content, stored) in files) {
                val bytes = content.encodeToByteArray()
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.crc = CRC32().apply { update(bytes) }.value
                }
                archive.putNextEntry(entry)
                archive.write(bytes)
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
