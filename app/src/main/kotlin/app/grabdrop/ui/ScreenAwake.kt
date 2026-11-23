package app.grabdrop.ui

import app.grabdrop.core.node.OutgoingState

/**
 * How long the screen stays on after something is staged: long enough to reach for the gesture.
 * After that the phone's own screen timeout applies again, so a forgotten item does not keep the
 * screen (and the camera, which only runs while the screen is on) going indefinitely.
 */
const val STAGED_AWAKE_MS = 120_000L

/**
 * Whether GrabDrop keeps the screen on. A phone's screen timeout can be as short as 15 seconds, and
 * when the screen goes off the camera stops, so a hand gesture the person is about to make would be
 * lost. The screen stays on while something is held here or being offered here (both last about
 * 20 seconds), while a drop is arriving, and for [STAGED_AWAKE_MS] after something was staged.
 */
fun keepScreenOn(outgoing: OutgoingState?, offerShown: Boolean, receiving: Boolean, stagedRecently: Boolean): Boolean =
    outgoing.isActive() || offerShown || receiving || stagedRecently
