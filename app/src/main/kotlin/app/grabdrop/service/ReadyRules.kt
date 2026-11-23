package app.grabdrop.service

/**
 * Ready mode's rules, kept pure (see [ReadyService] for the Android side).
 *
 * With Ready mode on, this phone is a place to drop things even while GrabDrop is not on screen: its
 * link to paired phones stays up, and when one of them grabs something the camera watches for a hand
 * opening over this phone and catches it, the way GrabDrop does on screen. The camera watches only
 * while something is actually waiting to be caught, the screen is on and GrabDrop itself is not on
 * screen (then GrabDrop's own camera watches instead: one camera user at a time).
 */
object ReadyRules {
    /** Whether Ready mode's camera should watch for a catch right now. */
    fun watches(
        readyOn: Boolean,
        appVisible: Boolean,
        offerWaiting: Boolean,
        cameraGranted: Boolean,
        screenOn: Boolean,
        gesturesSupported: Boolean,
        unlocked: Boolean = true,
    ): Boolean = readyOn && !appVisible && offerWaiting && cameraGranted && screenOn && gesturesSupported && unlocked

    /** Whether to show the heads-up "drop it here" notice for a waiting offer (GrabDrop's own sheet shows it when on screen). */
    fun announces(readyOn: Boolean, appVisible: Boolean, offerWaiting: Boolean): Boolean = readyOn && !appVisible && offerWaiting

    /** What the ongoing notification says. */
    fun status(offerFrom: String?, watching: Boolean, cameraGranted: Boolean): String = when {
        offerFrom != null && watching -> "$offerFrom is holding something for you. Open your hand over this phone to catch it."
        offerFrom != null -> "$offerFrom is holding something for you. Tap Catch."
        cameraGranted -> "Ready to catch from paired phones, even with GrabDrop closed."
        else -> "Ready to catch from paired phones. Allow the camera in GrabDrop to catch by hand."
    }
}
