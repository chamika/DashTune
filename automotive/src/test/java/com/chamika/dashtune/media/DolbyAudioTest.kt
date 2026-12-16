package com.chamika.dashtune.media

import android.content.Context
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.preference.PreferenceManager
import com.chamika.dashtune.BuildConfig
import androidx.test.core.app.ApplicationProvider
import com.chamika.dashtune.media.DolbyAudio.CODEC_AC3
import com.chamika.dashtune.media.DolbyAudio.CODEC_AC4
import com.chamika.dashtune.media.DolbyAudio.CODEC_EAC3
import com.chamika.dashtune.media.DolbyAudio.KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI
import com.chamika.dashtune.media.DolbyAudio.KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI
import com.chamika.dashtune.media.DolbyAudio.KEY_IMMERSIVE_AUDIO
import com.chamika.dashtune.media.DolbyAudio.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DolbyAudioTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        DolbyAudio.resetForTest()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    // --- directPlayContainers ---

    @Test
    fun `nothing refused sends the request 1_7_2 sent, whatever the probe says`() {
        DolbyAudio.resetForTest(support = emptySet(), atmos = false)
        assertEquals(
            listOf("flac", "mp3", "m4a", "aac", "ogg"),
            DolbyAudio.directPlayContainers(context)
        )
    }

    @Test
    fun `a refused codec is excluded so Jellyfin converts it`() {
        assertEquals(
            listOf("flac", "mp3", "m4a|-eac3", "aac", "ogg"),
            DolbyAudio.directPlayContainers(setOf(CODEC_EAC3))
        )
        assertEquals(
            listOf("flac", "mp3", "m4a|-eac3|ac3|ac4", "aac", "ogg"),
            DolbyAudio.directPlayContainers(setOf(CODEC_AC4, CODEC_EAC3, CODEC_AC3))
        )
    }

    @Test
    fun `no entry contains a comma, which Jellyfin would split into separate containers`() {
        DolbyAudio.directPlayContainers(setOf(CODEC_EAC3, CODEC_AC3, CODEC_AC4)).forEach {
            assertFalse(it, it.contains(','))
        }
    }

    // --- refuse ---

    @Test
    fun `refusing a codec changes the request and survives a restart`() {
        assertTrue(DolbyAudio.refuse(context, CODEC_EAC3))
        assertFalse(DolbyAudio.refuse(context, CODEC_EAC3))
        assertEquals(
            listOf("flac", "mp3", "m4a|-eac3", "aac", "ogg"),
            DolbyAudio.directPlayContainers(context)
        )
        DolbyAudio.resetForTest() // a new process reads it back from prefs
        assertEquals(setOf(CODEC_EAC3), DolbyAudio.refusedCodecs(context))
    }

    @Test
    fun `a refusal from an older build is forgotten`() {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putStringSet("dolby_refused_codecs", setOf(CODEC_EAC3))
            .putInt("dolby_refused_version", BuildConfig.VERSION_CODE - 1)
            .commit()
        assertEquals(emptySet<String>(), DolbyAudio.refusedCodecs(context))
    }

    // --- unplayableCodec ---

    @Test
    fun `an unselected Dolby track with nothing else selected is unplayable`() {
        val tracks = Tracks(listOf(group(format(MimeTypes.AUDIO_E_AC3_JOC), selected = false)))
        assertEquals(CODEC_EAC3, DolbyAudio.unplayableCodec(tracks))
    }

    @Test
    fun `a selected Dolby track, or no tracks yet, is not unplayable`() {
        val tracks = Tracks(listOf(group(format(MimeTypes.AUDIO_E_AC3), selected = true)))
        assertNull(DolbyAudio.unplayableCodec(tracks))
        assertNull(DolbyAudio.unplayableCodec(Tracks.EMPTY))
        val aac = Tracks(listOf(group(format(MimeTypes.AUDIO_AAC), selected = false)))
        assertNull(DolbyAudio.unplayableCodec(aac))
    }

    @Test
    fun `a renderer failure on a Dolby format names its codec`() {
        val error = ExoPlaybackException.createForRenderer(
            RuntimeException("no decoder"), "audio", 1, format(MimeTypes.AUDIO_AC4),
            C.FORMAT_UNSUPPORTED_TYPE, false, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        )
        assertEquals(CODEC_AC4, DolbyAudio.unplayableCodec(error))
    }

    @Test
    fun `a network failure is not a Dolby failure`() {
        val error = ExoPlaybackException.createForSource(
            java.io.IOException("down"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        )
        assertNull(DolbyAudio.unplayableCodec(error))
    }

    // --- isTranscoding ---

    @Test
    fun `an MP3 stream from an MP4 file is a conversion`() {
        assertTrue(DolbyAudio.isTranscoding(false, "mov,mp4,m4a,3gp,3g2,mj2", MimeTypes.AUDIO_MPEG))
    }

    @Test
    fun `an MP3 file, an E-AC-3 stream or an unknown container is direct play`() {
        assertFalse(DolbyAudio.isTranscoding(false, "mp3", MimeTypes.AUDIO_MPEG))
        assertFalse(DolbyAudio.isTranscoding(false, "mov,mp4,m4a,3gp,3g2,mj2", MimeTypes.AUDIO_E_AC3_JOC))
        assertFalse(DolbyAudio.isTranscoding(false, null, MimeTypes.AUDIO_MPEG))
    }

    @Test
    fun `a bitrate cap is always a conversion`() {
        assertTrue(DolbyAudio.isTranscoding(true, "flac", MimeTypes.AUDIO_FLAC))
    }

    @Test
    fun `detection runs without throwing and is cached`() {
        val first = DolbyAudio.supportedCodecs(context)
        assertSame(first, DolbyAudio.supportedCodecs(context))
    }

    // --- kindOf ---

    @Test
    fun `E-AC-3 JOC is Atmos`() {
        assertEquals(Kind.ATMOS, DolbyAudio.kindOf(format(MimeTypes.AUDIO_E_AC3_JOC)))
    }

    @Test
    fun `other Dolby formats are Dolby Audio`() {
        assertEquals(Kind.DOLBY_AUDIO, DolbyAudio.kindOf(format(MimeTypes.AUDIO_E_AC3)))
        assertEquals(Kind.DOLBY_AUDIO, DolbyAudio.kindOf(format(MimeTypes.AUDIO_AC3)))
        assertEquals(Kind.DOLBY_AUDIO, DolbyAudio.kindOf(format(MimeTypes.AUDIO_AC4)))
    }

    @Test
    fun `everything else is not Dolby`() {
        assertEquals(Kind.NONE, DolbyAudio.kindOf(format(MimeTypes.AUDIO_AAC)))
        assertEquals(Kind.NONE, DolbyAudio.kindOf(format(MimeTypes.AUDIO_MPEG)))
        assertEquals(Kind.NONE, DolbyAudio.kindOf(format(MimeTypes.AUDIO_FLAC)))
    }

    @Test
    fun `kindOf tracks reads the selected audio track`() {
        val tracks = Tracks(
            listOf(
                group(format(MimeTypes.AUDIO_AAC), selected = false),
                group(format(MimeTypes.AUDIO_E_AC3_JOC), selected = true),
            )
        )
        assertEquals(Kind.ATMOS, DolbyAudio.kindOf(tracks))
    }

    @Test
    fun `kindOf tracks is none when nothing is selected`() {
        val tracks = Tracks(listOf(group(format(MimeTypes.AUDIO_E_AC3_JOC), selected = false)))
        assertEquals(Kind.NONE, DolbyAudio.kindOf(tracks))
        assertEquals(Kind.NONE, DolbyAudio.kindOf(Tracks.EMPTY))
    }

    // --- formatExtras / isMarked ---

    @Test
    fun `Atmos sets the immersive flag and keeps the item's own extras`() {
        val base = Bundle().apply { putBoolean(MediaItemFactory.IS_AUDIOBOOK_KEY, true) }

        val extras = DolbyAudio.formatExtras(context, base, Kind.ATMOS)

        assertNotNull(extras)
        assertEquals(1L, extras!!.getLong(KEY_IMMERSIVE_AUDIO))
        assertTrue(extras.getBoolean(MediaItemFactory.IS_AUDIOBOOK_KEY))
        assertFalse("the item's bundle must not be mutated", base.containsKey(KEY_IMMERSIVE_AUDIO))
        assertTrue(DolbyAudio.isMarked(extras, Kind.ATMOS))
    }

    @Test
    fun `logos are left out while the app does not ship Dolby's drawables`() {
        val extras = DolbyAudio.formatExtras(context, null, Kind.ATMOS)!!
        assertFalse(extras.containsKey(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))
        assertFalse(extras.containsKey(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI))
    }

    @Test
    fun `Dolby Audio with no logos has nothing to add`() {
        assertNull(DolbyAudio.formatExtras(context, Bundle(), Kind.DOLBY_AUDIO))
    }

    @Test
    fun `a plain item is not marked as Atmos`() {
        assertFalse(DolbyAudio.isMarked(Bundle(), Kind.ATMOS))
        assertFalse(DolbyAudio.isMarked(null, Kind.ATMOS))
        assertTrue(DolbyAudio.isMarked(null, Kind.NONE))
    }

    // --- capability detail ---

    private val none = DolbyAudio.FormatSupport(passthrough = false, decoder = false)

    @Test
    fun `Atmos support alone lets E-AC-3 through`() {
        val detail = mapOf(
            "eac3-joc" to DolbyAudio.FormatSupport(passthrough = true, decoder = false),
            "eac3" to none, "ac3" to none, "ac4" to none,
        )
        assertEquals(setOf(CODEC_EAC3), DolbyAudio.codecsFrom(detail))
    }

    @Test
    fun `a plain E-AC-3 decoder also lets E-AC-3 through`() {
        val detail = mapOf(
            "eac3-joc" to none,
            "eac3" to DolbyAudio.FormatSupport(passthrough = false, decoder = true),
            "ac3" to DolbyAudio.FormatSupport(passthrough = false, decoder = true),
            "ac4" to none,
        )
        assertEquals(setOf(CODEC_EAC3, CODEC_AC3), DolbyAudio.codecsFrom(detail))
    }

    @Test
    fun `the support key keeps Atmos apart from plain E-AC-3`() {
        val detail = linkedMapOf(
            "eac3-joc" to none,
            "eac3" to DolbyAudio.FormatSupport(passthrough = true, decoder = true),
            "ac3" to DolbyAudio.FormatSupport(passthrough = false, decoder = true),
            "ac4" to none,
        )
        assertEquals(
            "eac3-joc=none eac3=passthrough+decoder ac3=decoder ac4=none",
            DolbyAudio.describe(detail)
        )
    }

    // --- badge ---

    @Test
    fun `Atmos is badged only on a car that can play Atmos`() {
        assertEquals(Kind.ATMOS, DolbyAudio.badgeKind(Kind.ATMOS, atmosPlayable = true))
        assertEquals(
            "a car that only decodes plain E-AC-3 drops the Atmos objects",
            Kind.DOLBY_AUDIO, DolbyAudio.badgeKind(Kind.ATMOS, atmosPlayable = false)
        )
    }

    @Test
    fun `other kinds keep their badge`() {
        assertEquals(Kind.DOLBY_AUDIO, DolbyAudio.badgeKind(Kind.DOLBY_AUDIO, atmosPlayable = false))
        assertEquals(Kind.NONE, DolbyAudio.badgeKind(Kind.NONE, atmosPlayable = true))
    }

    @Test
    fun `canPlayAtmos uses the detected support`() {
        DolbyAudio.resetForTest(setOf(CODEC_EAC3), atmos = false)
        assertFalse(DolbyAudio.canPlayAtmos(context))
        DolbyAudio.resetForTest(setOf(CODEC_EAC3), atmos = true)
        assertTrue(DolbyAudio.canPlayAtmos(context))
    }

    @Test
    fun `an Atmos bitstream at the amplifier proves Atmos whatever the probe said`() {
        DolbyAudio.resetForTest(setOf(CODEC_EAC3), atmos = false)
        DolbyAudio.onAtmosPassthrough()
        assertTrue(DolbyAudio.canPlayAtmos(context))
    }

    @Test
    fun `canPlayAtmos runs detection when nothing is cached`() {
        // The test device has no Dolby decoder or pass-through.
        assertFalse(DolbyAudio.canPlayAtmos(context))
    }

    // --- playback summary ---

    @Test
    fun `an Atmos bitstream sent to the amplifier is reported as passthrough`() {
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).setChannelCount(6).setSampleRate(48000).build()
        assertEquals(
            "audio/eac3-joc 6ch 48000Hz -> passthrough E-AC-3 JOC",
            DolbyAudio.playbackSummary(format, C.ENCODING_E_AC3_JOC, android.media.AudioFormat.CHANNEL_OUT_STEREO)
        )
    }

    @Test
    fun `a decoded track is reported as PCM with its channel count`() {
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_E_AC3).setChannelCount(6).setSampleRate(48000).build()
        assertEquals(
            "audio/eac3 6ch 48000Hz -> decoded to PCM 6ch",
            DolbyAudio.playbackSummary(format, C.ENCODING_PCM_16BIT, android.media.AudioFormat.CHANNEL_OUT_5POINT1)
        )
    }

    private fun format(mimeType: String): Format =
        Format.Builder().setSampleMimeType(mimeType).build()

    private fun group(format: Format, selected: Boolean) = Tracks.Group(
        TrackGroup(format),
        /* adaptiveSupported= */ false,
        intArrayOf(C.FORMAT_HANDLED),
        booleanArrayOf(selected)
    )
}
