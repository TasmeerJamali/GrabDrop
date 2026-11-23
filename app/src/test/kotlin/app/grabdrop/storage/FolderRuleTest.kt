package app.grabdrop.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderRuleTest {
    private fun folder(storeMime: String, contentMime: String) = MediaStoreSink.folderFor(storeMime, contentMime)

    @Test
    fun eachKindGoesToItsSharedFolder() {
        assertEquals("Pictures", folder("image/jpeg", "image/jpeg"))
        assertEquals("Pictures", folder("image/heic", "image/heif"))
        assertEquals("Movies", folder("video/mp4", "video/mp4"))
        assertEquals("Music", folder("audio/mpeg", "audio/mpeg"))
        assertEquals("Download", folder("application/pdf", "application/pdf"))
        assertEquals("Download", folder("text/plain", "text/plain"))
    }

    @Test
    fun theFolderNeedsTheNameAndTheBytesToAgree() {
        // A TypeScript file is named ".ts", which Android maps to MPEG video: it is still not a video.
        assertEquals("Download", folder("video/mp2ts", "text/x-typescript"))
        // A photo misnamed ".docx" goes to Download: its name and its bytes disagree.
        assertEquals("Download", folder("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "image/jpeg"))
        // An MP3 misnamed ".jpg" does not land in Pictures.
        assertEquals("Download", folder("image/jpeg", "audio/mpeg"))
    }

    @Test
    fun androidNineUsesTheSharedFoldersOnlyWithBothStoragePermissions() {
        // Write without read happened in practice (adb grants one permission at a time): Android 9
        // then hides the shared folders from the app, so it must fall back to its own folders.
        assertEquals(false, MediaStoreSink.sharedFoldersUsable(read = false, write = true))
        assertEquals(false, MediaStoreSink.sharedFoldersUsable(read = true, write = false))
        assertEquals(false, MediaStoreSink.sharedFoldersUsable(read = false, write = false))
        assertEquals(true, MediaStoreSink.sharedFoldersUsable(read = true, write = true))
    }
}
