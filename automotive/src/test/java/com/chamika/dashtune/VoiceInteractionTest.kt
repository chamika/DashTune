package com.chamika.dashtune

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class VoiceInteractionTest {

    @Test
    fun `an assistant answer counts`() {
        assertTrue(VoiceInteraction.isActive(listOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_ASSISTANT), emptyList()))
    }

    @Test
    fun `the assistant listening counts`() {
        assertTrue(VoiceInteraction.isActive(emptyList(), listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION)))
    }

    @Test
    fun `our own music, navigation prompts and system sounds do not count`() {
        assertFalse(
            VoiceInteraction.isActive(
                listOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                ),
                emptyList(),
            )
        )
    }

    @Test
    fun `an always-on hotword detector does not count`() {
        assertFalse(VoiceInteraction.isActive(emptyList(), listOf(VoiceInteraction.AUDIO_SOURCE_HOTWORD)))
    }

    @Test
    fun `reads the assistant's player from the audio manager`() {
        val audioManager = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(AudioManager::class.java)
        assertFalse(VoiceInteraction.isActive(audioManager))

        shadowOf(audioManager).setActivePlaybackConfigurationsFor(
            listOf(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        )
        assertTrue(VoiceInteraction.isActive(audioManager))
    }

    @Test
    fun `reads the assistant's capture from the audio manager`() {
        val audioManager = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(AudioManager::class.java)
        shadowOf(audioManager).setActiveRecordingConfigurations(
            listOf(
                shadowOf(audioManager).createActiveRecordingConfiguration(
                    0, MediaRecorder.AudioSource.VOICE_RECOGNITION, "assistant",
                )
            ),
            true,
        )
        assertTrue(VoiceInteraction.isActive(audioManager))
    }
}
