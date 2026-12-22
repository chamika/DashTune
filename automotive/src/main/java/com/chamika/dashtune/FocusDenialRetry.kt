package com.chamika.dashtune

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import com.chamika.dashtune.Constants.LOG_TAG

/**
 * Asks again when a play request's audio focus was refused outright.
 *
 * ExoPlayer requests focus inside play(). When the request is refused — the car's audio may
 * still be coming up right after it starts — the player turns playWhenReady straight back off
 * with reason AUDIO_FOCUS_LOSS and never asks again. Nothing is suppressed, so the service's
 * transient-loss watchdog does not see it either: the start-up auto-play, or a tap, is simply
 * lost.
 *
 * Deliberately narrow. Only a refusal that lands right after the request counts; a loss that
 * comes later is another app (a call, the radio) legitimately taking over and is left alone.
 * A few attempts at most, and an explicit pause cancels them.
 *
 * [recoverFocus] is the exception. The service's watchdog uses it when playback has sat in a
 * transient loss so long that the focus may never come back, and that can be a phone call that
 * is simply still going: asking again gives focus up, the car refuses it for the call, and no
 * GAIN follows when the call ends. So a refusal after a recovery is asked again slowly for as
 * long as a call might last. Only a call or an assistant can refuse media focus (another media
 * app would lose it to us), so these slow attempts cannot fight the radio. They can cut off an
 * assistant, though: on the car a media request is granted over it. So a slow attempt is put off
 * while [holdOff] says an assistant is in a conversation.
 */
class FocusDenialRetry(
    private val player: Player,
    private val handler: Handler,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val holdOff: () -> Boolean = { false },
) : Player.Listener {

    companion object {
        /** A refusal arrives within milliseconds of the request; a real loss comes much later. */
        internal const val DENIAL_WINDOW_MS = 500L
        internal const val RETRY_DELAY_MS = 2_000L
        internal const val MAX_RETRIES = 5

        /** After [recoverFocus], how often a refused request is made again, and for how long. */
        internal const val SLOW_RETRY_DELAY_MS = 5_000L
        internal const val SLOW_RETRY_WINDOW_MS = 15 * 60 * 1000L
    }

    private var lastPlayRequestAtMs = Long.MIN_VALUE
    private var retries = 0
    private var retrying = false

    /** Set from [recoverFocus] until playback resumes, the user acts, or the window runs out. */
    private var slowSinceMs: Long? = null
    private var recovering = false

    /** Playback has outlived the window a refusal lands in, so focus really was granted. */
    private val granted = Runnable {
        retries = 0
        slowSinceMs = null
    }

    /** Gives up focus and asks again, retrying slowly if it is refused. See the class doc. */
    fun recoverFocus() {
        slowSinceMs = clock()
        recovering = true
        try {
            player.playWhenReady = false
            player.playWhenReady = true
        } finally {
            recovering = false
        }
    }

    private val retry = Runnable {
        val slowSince = slowSinceMs
        if (slowSince != null && holdOff()) {
            if (clock() - slowSince < SLOW_RETRY_WINDOW_MS) {
                scheduleRetry(SLOW_RETRY_DELAY_MS)
            } else {
                slowSinceMs = null
            }
            return@Runnable
        }
        if (!player.playWhenReady && player.mediaItemCount > 0) {
            Log.w(LOG_TAG, "Audio focus was refused; asking again ($retries/$MAX_RETRIES)")
            retrying = true
            player.play()
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady) {
            // A fresh request from anyone but us gets the full set of attempts, and ends a
            // recovery: the user has taken over.
            if (!retrying && !recovering) {
                retries = 0
                slowSinceMs = null
            }
            retrying = false
            lastPlayRequestAtMs = clock()
            return
        }

        // The recovery's own pause, on its way to asking again.
        if (recovering && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) return

        handler.removeCallbacks(retry)
        handler.removeCallbacks(granted)
        val refusedAtRequest = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS &&
            clock() - lastPlayRequestAtMs <= DENIAL_WINDOW_MS
        if (!refusedAtRequest) {
            retries = 0
            slowSinceMs = null
            return
        }
        val slowSince = slowSinceMs
        if (slowSince != null) {
            if (clock() - slowSince < SLOW_RETRY_WINDOW_MS) {
                FirebaseUtils.safeLog("Audio focus refused after recovery; asking again in ${SLOW_RETRY_DELAY_MS}ms")
                scheduleRetry(SLOW_RETRY_DELAY_MS)
            } else {
                Log.w(LOG_TAG, "Audio focus still refused ${SLOW_RETRY_WINDOW_MS}ms after recovery; giving up")
                slowSinceMs = null
            }
            return
        }
        if (retries < MAX_RETRIES) {
            retries++
            FirebaseUtils.safeLog("Audio focus refused at play; retry $retries scheduled")
            scheduleRetry(RETRY_DELAY_MS)
        } else {
            Log.w(LOG_TAG, "Audio focus still refused after $MAX_RETRIES attempts; giving up")
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            handler.removeCallbacks(retry)
            // Not proof of focus yet: ExoPlayer asks for it on its playback thread, and a prepared
            // player says it is playing until the refusal comes back. Counting that as success
            // reset the attempts every time, so a refused play() was asked again without end.
            handler.removeCallbacks(granted)
            handler.postDelayed(granted, DENIAL_WINDOW_MS)
        }
    }

    private fun scheduleRetry(delayMs: Long) {
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, delayMs)
    }

    fun release() {
        handler.removeCallbacks(retry)
        handler.removeCallbacks(granted)
    }
}
