package com.chamika.dashtune.media

import android.content.Context
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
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
    }

    // --- directPlayContainers ---

    @Test
    fun `a car with no Dolby support has Jellyfin convert Dolby audio in MP4 files`() {
        assertEquals(
            listOf("flac", "mp3", "m4a|-eac3|ac3|ac4", "aac", "ogg"),
            DolbyAudio.directPlayContainers(emptySet())
        )
    }

    @Test
    fun `a car that plays every Dolby codec gets the request it always had`() {
        assertEquals(
            listOf("flac", "mp3", "m4a", "aac", "ogg"),
            DolbyAudio.directPlayContainers(setOf(CODEC_EAC3, CODEC_AC3, CODEC_AC4))
        )
    }

    @Test
    fun `only the codecs the car cannot play are excluded`() {
        assertEquals(
            listOf("flac", "mp3", "m4a|-ac4", "aac", "ogg"),
            DolbyAudio.directPlayContainers(setOf(CODEC_EAC3, CODEC_AC3))
        )
    }

    @Test
    fun `no entry contains a comma, which Jellyfin would split into separate containers`() {
        DolbyAudio.directPlayContainers(emptySet()).forEach {
            assertFalse(it, it.contains(','))
        }
    }

    @Test
    fun `the context overload uses the detected support`() {
        DolbyAudio.resetForTest(setOf(CODEC_EAC3))
        assertEquals(
            listOf("flac", "mp3", "m4a|-ac3|ac4", "aac", "ogg"),
            DolbyAudio.directPlayContainers(context)
        )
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
