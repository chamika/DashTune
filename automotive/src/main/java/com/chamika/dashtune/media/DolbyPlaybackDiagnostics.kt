package com.chamika.dashtune.media

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import com.chamika.dashtune.Constants.LOG_TAG
import com.chamika.dashtune.FirebaseUtils

/**
 * Reports how the car actually played a Dolby track: which format arrived (Atmos is
 * `audio/eac3-joc`) and whether it went to the amplifier as a Dolby bitstream or was decoded to
 * PCM, which drops the Atmos objects.
 *
 * Atmos only happens on testers' cars, and a custom key reaches Crashlytics only with an event,
 * so each distinct summary is recorded once per process as a [DolbyPlaybackReport] non-fatal.
 * Crashlytics uploads it on the app's next start.
 */
@OptIn(UnstableApi::class)
class DolbyPlaybackDiagnostics(
    private val audioFormat: () -> Format?,
    /** Called when an E-AC-3 JOC bitstream goes out to the car, so the Atmos badge can follow. */
    private val onAtmosPassthrough: () -> Unit = {},
) : AnalyticsListener {

    private val reported = mutableSetOf<String>()

    override fun onAudioTrackInitialized(
        eventTime: AnalyticsListener.EventTime,
        audioTrackConfig: AudioSink.AudioTrackConfig
    ) {
        val format = audioFormat() ?: return
        if (DolbyAudio.kindOf(format) == DolbyAudio.Kind.NONE) return
        val summary = DolbyAudio.playbackSummary(
            format, audioTrackConfig.encoding, audioTrackConfig.channelConfig
        )
        Log.i(LOG_TAG, "Dolby playback: $summary")
        FirebaseUtils.safeSetCustomKey("dolby_playing", summary)
        if (reported.add(summary)) {
            FirebaseUtils.safeRecordException(DolbyPlaybackReport(summary))
        }
        if (audioTrackConfig.encoding == C.ENCODING_E_AC3_JOC) {
            DolbyAudio.onAtmosPassthrough()
            onAtmosPassthrough()
        }
    }
}

/** Not an error: the carrier that gets [DolbyPlaybackDiagnostics]'s summary into Crashlytics. */
class DolbyPlaybackReport(summary: String) : Exception(summary)
