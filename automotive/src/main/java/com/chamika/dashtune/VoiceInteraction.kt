package com.chamika.dashtune

import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build

/**
 * Whether an assistant (Google Assistant, Gemini) is in the middle of a conversation.
 *
 * The assistant takes transient focus while it listens and speaks. A long answer outlasts the
 * service's 8s focus watchdog, and the watchdog's re-request is granted over the assistant on
 * the car (XC40, Android 13): the answer is cut off and the song comes back. So the watchdog asks
 * this first and waits while it is true.
 *
 * Signals, from what a third-party app can see of other apps' audio:
 * - a player with [AudioAttributes.USAGE_ASSISTANT], the assistant's spoken answer;
 * - a microphone capture, the assistant listening. Hotword capture (an always-on "Hey Google"
 *   detector) and silenced captures do not count; they are not a conversation.
 *
 * Neither says whether the player is actually playing (that is a system API), and an app can
 * keep an idle player around. So the watchdog waits on this for a bounded time only.
 */
object VoiceInteraction {

    /** `MediaRecorder.AudioSource.HOTWORD`, a system API constant. */
    internal const val AUDIO_SOURCE_HOTWORD = 1999

    fun isActive(audioManager: AudioManager): Boolean {
        val usages = try {
            audioManager.activePlaybackConfigurations.map { it.audioAttributes.usage }
        } catch (e: RuntimeException) {
            emptyList()
        }
        val sources = try {
            audioManager.activeRecordingConfigurations
                .filter { Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !it.isClientSilenced }
                .map { it.clientAudioSource }
        } catch (e: RuntimeException) {
            emptyList()
        }
        return isActive(usages, sources)
    }

    internal fun isActive(playbackUsages: List<Int>, recordingSources: List<Int>): Boolean =
        AudioAttributes.USAGE_ASSISTANT in playbackUsages ||
            recordingSources.any { it != AUDIO_SOURCE_HOTWORD }
}
