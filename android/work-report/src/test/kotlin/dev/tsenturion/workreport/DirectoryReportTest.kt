package dev.tsenturion.workreport

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectoryReportTest {
    @Rule @JvmField
    val temporary = TemporaryFolder()

    @Test
    fun matchesFullPythonReportForTreeFixture() {
        val source = Path.of(requireNotNull(javaClass.getResource("/fixtures/tree")).toURI())
        val root = temporary.newFolder().toPath()
        assertTrue(source.toFile().copyRecursively(root.toFile(), overwrite = true))
        val ruleFiles = Files.walk(root).use { paths -> paths.filter { it.fileName.toString() == "gitignore.rules" }.toList() }
        for (rules in ruleFiles) Files.move(rules, rules.resolveSibling(".gitignore"))
        val expected = requireNotNull(javaClass.getResource("/fixtures/tree.expected.txt")).readText()
        assertEquals(expected, generateDirectoryReport(root))
    }

    @Test
    fun decodesBothUtf16ByteOrdersAndSeparatesBinaryFiles() {
        val root = temporary.newFolder().toPath()
        val content = "Привет, мир!\r\nВторая строка"
        Files.write(root.resolve("а-le.txt"), byteArrayOf(0xff.toByte(), 0xfe.toByte()) + content.toByteArray(Charsets.UTF_16LE))
        Files.write(root.resolve("б-be.txt"), byteArrayOf(0xfe.toByte(), 0xff.toByte()) + content.toByteArray(Charsets.UTF_16BE))
        Files.write(root.resolve("в-cp1251.txt"), content.toByteArray(Charset.forName("windows-1251")))
        Files.write(root.resolve("г-binary.bin"), byteArrayOf(0x1, 0x2, 0x3, 65, 66))
        val expected = buildString {
            for (name in listOf("а-le.txt", "б-be.txt", "в-cp1251.txt")) {
                appendLine("- $name")
                appendLine("    [Содержимое файла: $name]")
                appendLine("    Привет, мир!")
                appendLine("    Вторая строка")
            }
            appendLine("- г-binary.bin")
        }
        assertEquals(expected, generateDirectoryReport(root))
    }

    @Test
    fun inheritsRulesFromGitRootAndUsesFullCaseFolding() {
        val repository = temporary.newFolder().toPath()
        Files.createDirectory(repository.resolve(".git"))
        Files.writeString(repository.resolve(".gitignore"), "/код/hidden.txt\n*.tmp\n")
        val root = Files.createDirectory(repository.resolve("код"))
        Files.writeString(root.resolve(".gitignore"), "!keep.tmp\n")
        Files.writeString(root.resolve("hidden.txt"), "скрыт")
        Files.writeString(root.resolve("drop.tmp"), "скрыт")
        Files.writeString(root.resolve("keep.tmp"), "виден")
        Files.writeString(root.resolve("Straße.txt"), "первая строка")
        Files.writeString(root.resolve("Straw.txt"), "вторая строка")
        val report = generateDirectoryReport(root)
        assertFalse("hidden.txt" in report)
        assertFalse("drop.tmp" in report)
        assertTrue("- keep.tmp\n" in report)
        assertTrue(report.indexOf("- Straße.txt") in 0 until report.indexOf("- Straw.txt"))
    }
}
