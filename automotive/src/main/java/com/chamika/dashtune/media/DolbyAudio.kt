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
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.preference.PreferenceManager
import com.chamika.dashtune.BuildConfig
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
 *   codec. So Dolby files are sent as they are, and a car that turns out not to play one
 *   ([unplayableCodec]) has that codec [refuse]d: from then on [directPlayContainers] excludes
 *   it and Jellyfin converts those files to MP3. Deciding up front from [supportedCodecs] was
 *   tried in 1.7.3 and was wrong: a Polestar 3 that played E-AC-3 books in 1.7.2 reported no
 *   Dolby support and got stereo MP3. That probe now only feeds diagnostics and the badge.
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

    /** Set once an E-AC-3 JOC bitstream has actually gone out to the car, whatever the probe said. */
    @Volatile
    private var atmosSeen = false

    /** Dolby codecs this car failed to play; see [refusedCodecs]. */
    @Volatile
    private var cachedRefused: Set<String>? = null

    private const val REFUSED_PREF = "dolby_refused_codecs"
    private const val REFUSED_VERSION_PREF = "dolby_refused_version"
    private const val CAPABILITY_REPORTED_PREF = "dolby_capability_reported_version"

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
            reportCapabilityOnce(context, described)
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

    /**
     * The probe's answer, once per install and version, as a non-fatal. A key alone reaches
     * Crashlytics only with an event, and a tester's car that never crashes and never plays a
     * Dolby track (because it was converted) sent nothing at all in 1.7.3.
     */
    private fun reportCapabilityOnce(context: Context, described: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        if (prefs.getInt(CAPABILITY_REPORTED_PREF, -1) == BuildConfig.VERSION_CODE) return
        prefs.edit().putInt(CAPABILITY_REPORTED_PREF, BuildConfig.VERSION_CODE).apply()
        FirebaseUtils.safeRecordException(DolbyCapabilityReport(described))
    }

    @VisibleForTesting
    fun resetForTest(
        support: Set<String>? = null,
        atmos: Boolean? = null,
        refused: Set<String>? = null,
    ) {
        cachedSupport = support
        cachedAtmos = atmos
        cachedRefused = refused
        atmosSeen = false
    }

    /**
     * Whether this car can render Atmos (E-AC-3 JOC): the probe says so, or an E-AC-3 JOC
     * bitstream has already gone out to the amplifier ([onAtmosPassthrough]).
     */
    fun canPlayAtmos(context: Context): Boolean {
        if (atmosSeen) return true
        cachedAtmos?.let { return it }
        supportedCodecs(context)
        return atmosSeen || cachedAtmos == true
    }

    /** An AudioTrack opened for E-AC-3 JOC pass-through: proof the car takes Atmos. */
    fun onAtmosPassthrough() {
        atmosSeen = true
    }

    /**
     * The Dolby codecs this car failed to play with this build. Kept across restarts so each
     * process does not stumble on its first Dolby track again, and forgotten on an update, so
     * a new build gets to try again.
     */
    fun refusedCodecs(context: Context): Set<String> {
        cachedRefused?.let { return it }
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        val refused = if (prefs.getInt(REFUSED_VERSION_PREF, -1) == BuildConfig.VERSION_CODE) {
            prefs.getStringSet(REFUSED_PREF, null).orEmpty().toSet()
        } else {
            emptySet()
        }
        cachedRefused = refused
        return refused
    }

    /** Has Jellyfin convert [codec] from now on. Returns false if it already did. */
    fun refuse(context: Context, codec: String): Boolean {
        val current = refusedCodecs(context)
        if (codec in current) return false
        val updated = current + codec
        cachedRefused = updated
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext).edit()
            .putStringSet(REFUSED_PREF, updated)
            .putInt(REFUSED_VERSION_PREF, BuildConfig.VERSION_CODE)
            .apply()
        FirebaseUtils.safeSetCustomKey("dolby_refused", updated.sorted().joinToString(","))
        return true
    }

    /** The Jellyfin codec name for a Dolby [format], or null if it is not Dolby. */
    fun codecOf(format: Format?): String? = when (format?.sampleMimeType) {
        MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_E_AC3 -> CODEC_EAC3
        MimeTypes.AUDIO_AC3 -> CODEC_AC3
        MimeTypes.AUDIO_AC4 -> CODEC_AC4
        else -> null
    }

    /**
     * The Dolby codec the car could not play, when the stream's audio is Dolby and the player
     * selected no audio track at all. With no decoder and no pass-through ExoPlayer does not
     * fail: it leaves the track unselected and plays silence.
     */
    fun unplayableCodec(tracks: Tracks): String? {
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audio.isEmpty() || audio.any { it.isSelected }) return null
        for (group in audio) {
            for (i in 0 until group.length) codecOf(group.getTrackFormat(i))?.let { return it }
        }
        return null
    }

    private val DOLBY_FAILURES = setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    )

    /** The Dolby codec an audio renderer failed on (decoder or pass-through output), if any. */
    fun unplayableCodec(error: PlaybackException): String? {
        val e = error as? ExoPlaybackException ?: return null
        if (e.type != ExoPlaybackException.TYPE_RENDERER) return null
        if (e.errorCode !in DOLBY_FAILURES) return null
        return codecOf(e.rendererFormat)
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
        directPlayContainers(refusedCodecs(context))

    @VisibleForTesting
    fun directPlayContainers(refused: Set<String>): List<String> {
        val excluded = DOLBY_CODECS.filter { it in refused }
        if (excluded.isEmpty()) return BASE_CONTAINERS
        return BASE_CONTAINERS.map { container ->
            if (container == "m4a") "m4a|-" + excluded.joinToString("|") else container
        }
    }

    /**
     * Whether Jellyfin is converting the playing stream: a bitrate cap converts everything,
     * and otherwise an MP3 coming out of a file whose [container] is not MP3 was converted.
     * An unknown container counts as direct play.
     */
    fun isTranscoding(bitrateCapped: Boolean, container: String?, sampleMimeType: String?): Boolean {
        if (bitrateCapped) return true
        if (container.isNullOrEmpty() || sampleMimeType == null) return false
        val isMp3Source = container.split(',').any { it.trim().equals("mp3", ignoreCase = true) }
        return sampleMimeType == MimeTypes.AUDIO_MPEG && !isMp3Source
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

/** Not an error: carries the car's Dolby capability probe into Crashlytics. */
class DolbyCapabilityReport(described: String) : Exception(described)
