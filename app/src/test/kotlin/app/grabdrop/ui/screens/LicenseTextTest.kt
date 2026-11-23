package app.grabdrop.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseTextTest {
    private val mediapipe = """
        MediaPipe Tasks Privacy Notice

        Processing takes place on device.

        Abseil

        Apache License text
        =================
        ahash
        MIT text line 1
        MIT text line 2
        =================

        =================
        Protocol Buffers for Java
        Copyright 2008 Google Inc.
    """.trimIndent().replace("\n", "\r\n")

    @Test
    fun everyComponentGetsAHeadingAndItsText() {
        val blocks = LicenseText.parse("Thanks.", "Apache 2.0 terms", mediapipe)
        val headings = blocks.filterIsInstance<LicenseBlock.Heading>().map { it.text }
        assertEquals(listOf("Apache License 2.0", "MediaPipe notices", "MediaPipe Tasks Privacy Notice", "ahash", "Protocol Buffers for Java"), headings)
        val all = blocks.joinToString("\n") { if (it is LicenseBlock.Body) it.text else "#" + (it as LicenseBlock.Heading).text }
        assertTrue(all.contains("MIT text line 1\nMIT text line 2"))
        assertTrue(all.contains("Copyright 2008 Google Inc."))
        assertTrue("separators are not shown", !all.contains("====="))
        assertEquals("ids are unique", blocks.size, blocks.map { it.id }.toSet().size)
        assertEquals("Thanks.", (blocks.first() as LicenseBlock.Body).text)
        assertTrue("an empty notice adds no sections", LicenseText.parse("x", "y", "").count { it is LicenseBlock.Heading } == 2)
    }

    @Test
    fun theSummaryKeepsParagraphsWholeAndTurnsCapitalLinesIntoHeadings() {
        // Windows line endings, and one paragraph wrapped over two lines.
        val crlf = "" + 13.toChar() + 10.toChar()
        val summary = listOf(
            "Thanks to everyone.", "", "GOOGLE MEDIAPIPE (HAND TRACKING)", "",
            "tasks-vision 1.2.0.", "Apache License 2.0.", "", "KOTLIN", "", "Kotlin standard library.",
        ).joinToString(crlf)
        val blocks = LicenseText.parse(summary, "terms", "")
        val minor = blocks.filterIsInstance<LicenseBlock.Heading>().filter { !it.major }.map { it.text }
        assertEquals(listOf("GOOGLE MEDIAPIPE (HAND TRACKING)", "KOTLIN"), minor)
        val texts = blocks.filterIsInstance<LicenseBlock.Body>().filter { !it.mono }.map { it.text }
        assertEquals(listOf("Thanks to everyone.", "tasks-vision 1.2.0. Apache License 2.0.", "Kotlin standard library."), texts)
    }

    @Test
    fun longTextIsCutIntoSmallBlocksWithoutLosingAnything() {
        val paragraphs = (1..400).joinToString("\n\n") { "Paragraph $it " + "x".repeat(it % 50) }
        val hugeParagraph = (1..2_000).joinToString("\n") { "line $it" }
        val chunks = LicenseText.chunks(paragraphs + "\n\n" + hugeParagraph)
        assertTrue(chunks.all { it.length <= 3_100 })
        val rejoined = chunks.joinToString("\n")
        for (i in listOf(1, 200, 400)) assertTrue(rejoined.contains("Paragraph $i "))
        for (i in listOf(1, 1_000, 2_000)) assertTrue(rejoined.contains("line $i\n") || rejoined.endsWith("line $i"))
    }
}
