package app.grabdrop.service

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReadyRulesTest {
    @Test
    fun theCameraWatchesOnlyWhenEverythingCallsForIt() {
        assertTrue(ReadyRules.watches(readyOn = true, appVisible = false, offerWaiting = true, cameraGranted = true, screenOn = true, gesturesSupported = true))
        // Each condition on its own turns it off.
        assertFalse(ReadyRules.watches(false, false, true, true, true, true), "Ready mode off")
        assertFalse(ReadyRules.watches(true, true, true, true, true, true), "GrabDrop on screen watches with its own camera")
        assertFalse(ReadyRules.watches(true, false, false, true, true, true), "nothing waiting: no camera at all")
        assertFalse(ReadyRules.watches(true, false, true, false, true, true), "no camera permission")
        assertFalse(ReadyRules.watches(true, false, true, true, false, true), "screen off")
        assertFalse(ReadyRules.watches(true, false, true, true, true, false), "Android 8: no hand model")
        assertFalse(ReadyRules.watches(true, false, true, true, true, true, unlocked = false), "lockscreen: do not wake camera while locked")
    }

    @Test
    fun theNoticeShowsOnlyWhereGrabDropsOwnSheetDoesNot() {
        assertTrue(ReadyRules.announces(readyOn = true, appVisible = false, offerWaiting = true))
        assertFalse(ReadyRules.announces(true, true, true))
        assertFalse(ReadyRules.announces(true, false, false))
        assertFalse(ReadyRules.announces(false, false, true))
    }

    @Test
    fun theOngoingNotificationSaysWhatToDo() {
        assertTrue("Open your hand over this phone" in ReadyRules.status("Bravo", watching = true, cameraGranted = true))
        assertTrue("Tap Catch" in ReadyRules.status("Bravo", watching = false, cameraGranted = false))
        assertTrue("even with GrabDrop closed" in ReadyRules.status(null, watching = false, cameraGranted = true))
        assertTrue("Allow the camera" in ReadyRules.status(null, watching = false, cameraGranted = false))
        assertFalse(ReadyRules.status("Bravo", true, true).contains("—"), "plain hyphens only")
    }
}
