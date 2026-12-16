package com.chamika.dashtune.media

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import com.chamika.dashtune.FirebaseUtils
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DolbyPlaybackDiagnosticsTest {

    private var format: Format? = null
    private var atmosCallbacks = 0
    private val diagnostics = DolbyPlaybackDiagnostics({ format }, { atmosCallbacks++ })
    private val eventTime = mockk<AnalyticsListener.EventTime>(relaxed = true)

    @Before
    fun setUp() {
        mockkObject(FirebaseUtils)
        every { FirebaseUtils.safeRecordException(any()) } just runs
        every { FirebaseUtils.safeSetCustomKey(any(), any<String>()) } just runs
    }

    @After
    fun tearDown() {
        unmockkObject(FirebaseUtils)
        DolbyAudio.resetForTest()
    }

    @Test
    fun `an Atmos bitstream at the amplifier proves Atmos and refreshes the badge`() {
        format = audio(MimeTypes.AUDIO_E_AC3_JOC)
        DolbyAudio.resetForTest(setOf(DolbyAudio.CODEC_EAC3), atmos = false)

        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_E_AC3_JOC))

        assertEquals(1, atmosCallbacks)
        assertTrue(DolbyAudio.canPlayAtmos(androidx.test.core.app.ApplicationProvider.getApplicationContext()))
    }

    @Test
    fun `a decoded Atmos track proves nothing about Atmos`() {
        format = audio(MimeTypes.AUDIO_E_AC3_JOC)
        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_PCM_16BIT))
        assertEquals(0, atmosCallbacks)
    }

    @Test
    fun `an Atmos track is reported once with how it was played`() {
        format = audio(MimeTypes.AUDIO_E_AC3_JOC)
        val report = slot<Exception>()
        every { FirebaseUtils.safeRecordException(capture(report)) } just runs

        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_E_AC3_JOC))
        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_E_AC3_JOC))

        verify(exactly = 1) { FirebaseUtils.safeRecordException(any()) }
        assertEquals("audio/eac3-joc 6ch 48000Hz -> passthrough E-AC-3 JOC", report.captured.message)
        verify(exactly = 2) {
            FirebaseUtils.safeSetCustomKey("dolby_playing", "audio/eac3-joc 6ch 48000Hz -> passthrough E-AC-3 JOC")
        }
    }

    @Test
    fun `a different output path is reported again`() {
        format = audio(MimeTypes.AUDIO_E_AC3)

        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_E_AC3))
        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_PCM_16BIT))

        verify(exactly = 2) { FirebaseUtils.safeRecordException(any()) }
    }

    @Test
    fun `ordinary tracks are not reported`() {
        format = audio(MimeTypes.AUDIO_AAC)
        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_PCM_16BIT))

        format = null
        diagnostics.onAudioTrackInitialized(eventTime, config(C.ENCODING_PCM_16BIT))

        verify(exactly = 0) { FirebaseUtils.safeRecordException(any()) }
        verify(exactly = 0) { FirebaseUtils.safeSetCustomKey("dolby_playing", any<String>()) }
    }

    private fun audio(mimeType: String) = Format.Builder()
        .setSampleMimeType(mimeType).setChannelCount(6).setSampleRate(48000).build()

    private fun config(encoding: Int) = AudioSink.AudioTrackConfig(
        encoding, 48000, AudioFormat.CHANNEL_OUT_5POINT1,
        /* tunneling= */ false, /* offload= */ false, /* bufferSize= */ 0
    )
}
