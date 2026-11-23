package app.grabdrop.ui.components

import app.grabdrop.core.files.FileKind
import org.junit.Assert.assertEquals
import org.junit.Test

class GlyphsTest {
    @Test
    fun initialsTakeWholeCharacters() {
        assertEquals("PP", initialsOf("Pixel Phone"))
        assertEquals("D", initialsOf("Desk"))
        assertEquals("JD", initialsOf("jane-doe's laptop"))
        assertEquals("ÉL", initialsOf("élodie  laptop"))
        // An emoji is one character made of two UTF-16 units; half of one renders as a broken box.
        assertEquals("📱P", initialsOf("📱 Phone"))
        assertEquals("?", initialsOf(""))
        assertEquals("?", initialsOf("  -_ "))
    }

    @Test
    fun badgeShowsTheExtensionOrTheKind() {
        assertEquals("HEIC", badgeLabel(FileKind.IMAGE, "iphone.heic"))
        assertEquals("PDF", badgeLabel(FileKind.PDF, "Statement.pdf"))
        assertEquals("IMG", badgeLabel(FileKind.IMAGE, "photo"))
        assertEquals("DOC", badgeLabel(FileKind.DOCUMENT, "notes.backup"))
        assertEquals("FILE", badgeLabel(FileKind.OTHER, null))
        assertEquals("ZIP", badgeLabel(FileKind.ARCHIVE, ".zip"))
    }
}
