package com.chamika.dashtune.media

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.chamika.dashtune.FirebaseUtils
import com.chamika.dashtune.Constants.LOG_TAG

/**
 * Dolby Atmos and Dolby Audio (Dolby Digital, Dolby Digital Plus, AC-4) on the head unit.
 *
 * A car plays these either through a decoder in the head unit (MediaCodec) or by handing the
 * bitstream to a Dolby-capable amplifier (pass-through). ExoPlayer picks whichever path the car
 * has, so playback needs nothing special. Two things do:
 *
 * - **What Jellyfin sends.** Jellyfin reports every MP4-family file (.m4a, .m4b, .mp4) as the
 *   container `mov,mp4,m4a,3gp,3g2,mj2`, which matches the `m4a` direct-play entry whatever its
 *   codec. A car with no Dolby decoder was therefore sent E-AC-3 audiobooks it could not play.
 *   [directPlayContainers] excludes the Dolby codecs this car cannot play, so Jellyfin converts
 *   those files instead, and leaves the request unchanged on a car that can play them.
 * - **The now-playing badge.** [formatExtras] marks the playing item as Dolby Atmos or Dolby
 *   Audio so the host can show the format attribution.
 *
 * See Dolby's "Enabling Dolby Atmos and Dolby Audio in Android Automotive OS media apps".
 */
@OptIn(UnstableApi::class)
object DolbyAudio {

    /** Jellyfin (ffprobe) codec names for the Dolby formats ExoPlayer can hand to the car. */
    const val CODEC_AC3 = "ac3"
    const val CODEC_EAC3 = "eac3"
    const val CODEC_AC4 = "ac4"
    private val DOLBY_CODECS = listOf(CODEC_EAC3, CODEC_AC3, CODEC_AC4)

    /** Containers DashTune plays as they are; everything else Jellyfin converts to MP3. */
    private val BASE_CONTAINERS = listOf("flac", "mp3", "m4a", "aac", "ogg")

    // androidx.car.app.mediaextensions.MetadataExtras. Spelled out rather than pulling in the
    // whole car app library for four strings.
    const val KEY_IMMERSIVE_AUDIO = "androidx.car.app.mediaextensions.KEY_IMMERSIVE_AUDIO"
    const val KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI =
        "androidx.car.app.mediaextensions.KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI"
    const val KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI =
        "androidx.car.app.mediaextensions.KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI"

    // androidx.media.utils.MediaConstants.METADATA_VALUE_ATTRIBUTE_PRESENT
    private const val METADATA_VALUE_ATTRIBUTE_PRESENT = 1L

    /**
     * Dolby's official logo drawables, as named in its AAOS guide. They are trademark assets
     * and are not in the repo: drop them into res/drawable under these names and the badge
     * picks them up. Until then only the immersive-audio flag is sent.
     */
    private const val ATMOS_LOGO = "dlb_atms_horz"
    private const val DOLBY_AUDIO_LOGO = "dlb_audio_horz"
    private const val DOLBY_GLYPH = "dlb_dd_glyph"

    enum class Kind { NONE, DOLBY_AUDIO, ATMOS }

    @Volatile
    private var cachedSupport: Set<String>? = null

    /** Whether the car can render Atmos (E-AC-3 JOC) itself, set alongside [cachedSupport]. */
    @Volatile
    private var cachedAtmos: Boolean? = null

    /**
     * The Jellyfin codec names of the Dolby formats this car can play, by pass-through or a
     * decoder. Queried once per process: the answer is a property of the head unit, and the
     * stream URL is built for every track in every browse page.
     */
    fun supportedCodecs(context: Context): Set<String> {
        cachedSupport?.let { return it }
        val support = try {
            val detail = detect(context.applicationContext)
            // Only a tester's car can exercise this, so its answer goes into every crash report.
            // Atmos (JOC) is kept apart from plain E-AC-3: a car that can only decode E-AC-3
            // plays the same files, but drops the Atmos objects on the way.
            val described = describe(detail)
            Log.i(LOG_TAG, "Dolby support on this car: $described")
            FirebaseUtils.safeSetCustomKey("dolby_support", described)
            cachedAtmos = detail[FORMAT_EAC3_JOC]?.playable == true
            codecsFrom(detail)
        } catch (e: Exception) {
            // A failed query must not break browsing; assume no Dolby support, which only
            // means Jellyfin converts these files as it did before.
            Log.w(LOG_TAG, "Dolby capability check failed", e)
            FirebaseUtils.safeSetCustomKey("dolby_support", "check failed: ${e.javaClass.simpleName}")
            cachedAtmos = false
            emptySet()
        }
        FirebaseUtils.safeSetCustomKey("dolby_codecs", support.sorted().joinToString(",").ifEmpty { "none" })
        cachedSupport = support
        return support
    }

    @VisibleForTesting
    fun resetForTest(support: Set<String>? = null, atmos: Boolean? = null) {
        cachedSupport = support
        cachedAtmos = atmos
    }

    /** Whether this car can render Atmos (E-AC-3 JOC) by pass-through or a decoder. */
    fun canPlayAtmos(context: Context): Boolean {
        cachedAtmos?.let { return it }
        supportedCodecs(context)
        return cachedAtmos ?: false
    }

    /**
     * The badge for a track of [kind]. An Atmos stream on a car that can only play plain
     * E-AC-3 is decoded without its Atmos objects, so it is badged as Dolby Audio: an Atmos
     * badge there would tell the listener, and a tester, that Atmos works when it does not.
     */
    fun badgeKind(kind: Kind, atmosPlayable: Boolean): Kind =
        if (kind == Kind.ATMOS && !atmosPlayable) Kind.DOLBY_AUDIO else kind

    /** How the car can play one Dolby format: handed to the amplifier, decoded, both or neither. */
    data class FormatSupport(val passthrough: Boolean, val decoder: Boolean) {
        val playable: Boolean get() = passthrough || decoder

        override fun toString(): String = when {
            passthrough && decoder -> "passthrough+decoder"
            passthrough -> "passthrough"
            decoder -> "decoder"
            else -> "none"
        }
    }

    private const val FORMAT_EAC3_JOC = "eac3-joc"
    private const val FORMAT_EAC3 = "eac3"
    private const val FORMAT_AC3 = "ac3"
    private const val FORMAT_AC4 = "ac4"

    private fun detect(context: Context): Map<String, FormatSupport> {
        val attributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val passthrough = AudioCapabilities.getCapabilities(context, attributes, null)

        fun support(encoding: Int, mimeType: String) =
            FormatSupport(passthrough.supportsEncoding(encoding), hasDecoder(mimeType))

        return linkedMapOf(
            FORMAT_EAC3_JOC to support(C.ENCODING_E_AC3_JOC, MimeTypes.AUDIO_E_AC3_JOC),
            FORMAT_EAC3 to support(C.ENCODING_E_AC3, MimeTypes.AUDIO_E_AC3),
            FORMAT_AC3 to support(C.ENCODING_AC3, MimeTypes.AUDIO_AC3),
            FORMAT_AC4 to support(C.ENCODING_AC4, MimeTypes.AUDIO_AC4),
        )
    }

    /** The Jellyfin codecs to let through, from the per-format answer of [detect]. */
    @VisibleForTesting
    fun codecsFrom(detail: Map<String, FormatSupport>): Set<String> {
        fun playable(format: String) = detail[format]?.playable == true
        val supported = mutableSetOf<String>()
        // Jellyfin names both plain and Atmos E-AC-3 "eac3", so either one lets it through.
        if (playable(FORMAT_EAC3_JOC) || playable(FORMAT_EAC3)) supported += CODEC_EAC3
        if (playable(FORMAT_AC3)) supported += CODEC_AC3
        if (playable(FORMAT_AC4)) supported += CODEC_AC4
        return supported
    }

    /** e.g. "eac3-joc=passthrough eac3=passthrough+decoder ac3=decoder ac4=none". */
    @VisibleForTesting
    fun describe(detail: Map<String, FormatSupport>): String =
        detail.entries.joinToString(" ") { (format, support) -> "$format=$support" }

    /** How an opened AudioTrack carries [encoding]: as a Dolby bitstream, or decoded PCM. */
    fun outputPath(encoding: Int): String = when (encoding) {
        C.ENCODING_E_AC3_JOC -> "passthrough E-AC-3 JOC"
        C.ENCODING_E_AC3 -> "passthrough E-AC-3"
        C.ENCODING_AC3 -> "passthrough AC-3"
        C.ENCODING_AC4 -> "passthrough AC-4"
        else -> "decoded to PCM"
    }

    /**
     * One line on how a Dolby track reached the speakers, e.g.
     * "audio/eac3-joc 6ch 48000Hz -> passthrough E-AC-3 JOC" or "audio/eac3 6ch 48000Hz ->
     * decoded to PCM 6ch". The output channel count matters only for PCM: a pass-through track's
     * channel mask says nothing about what the amplifier renders.
     */
    fun playbackSummary(format: Format, encoding: Int, channelConfig: Int): String {
        val input = "${format.sampleMimeType} ${format.channelCount}ch ${format.sampleRate}Hz"
        val output = outputPath(encoding)
        return if (output == "decoded to PCM") {
            "$input -> $output ${Integer.bitCount(channelConfig)}ch"
        } else {
            "$input -> $output"
        }
    }

    private fun hasDecoder(mimeType: String): Boolean = try {
        MediaCodecUtil.getDecoderInfo(mimeType, /* secure= */ false, /* tunneling= */ false) != null
    } catch (e: MediaCodecUtil.DecoderQueryException) {
        false
    }

    /**
     * The `container` list for Jellyfin's universal audio endpoint. An entry may carry codecs
     * after `|`; a leading `-` makes them an exclusion list. The separator inside an entry has
     * to be `|`, since Jellyfin splits the parameter itself on commas.
     */
    fun directPlayContainers(context: Context): List<String> =
        directPlayContainers(supportedCodecs(context))

    @VisibleForTesting
    fun directPlayContainers(supported: Set<String>): List<String> {
        val unsupported = DOLBY_CODECS.filterNot { it in supported }
        if (unsupported.isEmpty()) return BASE_CONTAINERS
        return BASE_CONTAINERS.map { container ->
            if (container == "m4a") "m4a|-" + unsupported.joinToString("|") else container
        }
    }

    /** What the selected audio track of [tracks] is, for the now-playing badge. */
    fun kindOf(tracks: Tracks): Kind {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) return kindOf(group.getTrackFormat(i))
            }
        }
        return Kind.NONE
    }

    fun kindOf(format: Format): Kind = when (format.sampleMimeType) {
        MimeTypes.AUDIO_E_AC3_JOC -> Kind.ATMOS
        // AC-4 may or may not carry Atmos, and the format does not say which, so it is badged
        // as Dolby Audio rather than claiming Atmos for a stream that might be plain 5.1.
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_AC4 -> Kind.DOLBY_AUDIO
        else -> Kind.NONE
    }

    /** True if [extras] already carry the attribution for [kind], so no update is needed. */
    fun isMarked(extras: Bundle?, kind: Kind): Boolean = when (kind) {
        Kind.NONE -> true
        Kind.ATMOS -> extras?.getLong(KEY_IMMERSIVE_AUDIO, 0L) == METADATA_VALUE_ATTRIBUTE_PRESENT
        Kind.DOLBY_AUDIO -> extras?.containsKey(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI) == true
    }

    /**
     * [base] (the item's existing extras, left untouched) plus the format attribution for
     * [kind]. Atmos sets the immersive-audio flag; both kinds set Dolby's logos when the app
     * ships them. Returns null when there is nothing to add.
     */
    fun formatExtras(context: Context, base: Bundle?, kind: Kind): Bundle? {
        if (kind == Kind.NONE) return null
        val extras = Bundle(base ?: Bundle())
        if (kind == Kind.ATMOS) {
            extras.putLong(KEY_IMMERSIVE_AUDIO, METADATA_VALUE_ATTRIBUTE_PRESENT)
        }
        val logo = if (kind == Kind.ATMOS) ATMOS_LOGO else DOLBY_AUDIO_LOGO
        drawableUri(context, logo)?.let { extras.putString(KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI, it) }
        drawableUri(context, DOLBY_GLYPH)?.let { extras.putString(KEY_CONTENT_FORMAT_TINTABLE_SMALL_ICON_URI, it) }
        // Plain Dolby Audio with no logos shipped has nothing to show.
        return if (extras.size() == (base?.size() ?: 0)) null else extras
    }

    /** An android.resource URI for an optional drawable, or null if the app does not ship it. */
    @Suppress("DiscouragedApi") // The logos are optional assets, so they cannot be R references.
    private fun drawableUri(context: Context, name: String): String? {
        val id = context.resources.getIdentifier(name, "drawable", context.packageName)
        return if (id == 0) null else "android.resource://${context.packageName}/drawable/$name"
    }
}
