package dev.tsenturion.workreport

import java.nio.charset.CharacterCodingException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SingleFileReportTest {
    @Test
    fun formatsUtf8GoSourceWithUnixLineEndings() {
        val input = "\uFEFFpackage main  \r\n\r\nfunc main() {\r\n\tprintln(\"Привет\")\r\n}"
        val expected = "- main.go\n    [Содержимое файла: main.go]\n" +
            "    package main\n    \n    func main() {\n    \tprintln(\"Привет\")\n    }\n"
        assertEquals(expected, generateSingleFileReport("main.go", input.byteInputStream()))
    }

    @Test
    fun writesOnlyHeaderForEmptyFile() {
        val expected = "- Файл.txt\n    [Содержимое файла: Файл.txt]\n"
        assertEquals(expected, generateSingleFileReport("Файл.txt", "\uFEFF".byteInputStream()))
    }

    @Test
    fun rejectsInvalidUtf8AndPathAsName() {
        assertFailsWith<CharacterCodingException> {
            generateSingleFileReport("main.go", byteArrayOf(0xc0.toByte()).inputStream())
        }
        assertFailsWith<IllegalArgumentException> {
            generateSingleFileReport("../main.go", "package main".byteInputStream())
        }
    }
}
