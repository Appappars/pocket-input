package dev.pocketinput.service

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.os.Handler
import dev.pocketinput.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcAudioOutputTest {
    @Test
    fun distinguishesPhoneSpeakerWiredHeadphonesAndBluetooth() {
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_speaker),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) { "Phone model" },
        )
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_wired),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_WIRED_HEADPHONES) { null },
        )
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_bluetooth, "External speaker"),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) { "External speaker" },
        )
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_bluetooth_headset, "Earbuds"),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_BLE_HEADSET) { "Earbuds" },
        )
    }

    @Test
    fun retainsTypeWhenProductNameIsWithheldAndCleansAvailableNames() {
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_bluetooth),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) { throw SecurityException() },
        )
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_bluetooth),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, phoneModel = "Phone model") { "Phone model" },
        )
        assertEquals(
            PcAudioOutput(R.string.pc_audio_output_usb, "USB DAC"),
            PcAudioOutput.describe(AudioDeviceInfo.TYPE_USB_DEVICE) { " USB\u202e DAC\u0000 " },
        )
        assertNull(PcAudioOutput.describe(AudioDeviceInfo.TYPE_UNKNOWN) { null })
    }

    @Test
    fun doesNotUsePreferredDeviceWhenActualRoutingIsMissingOrInaccessible() {
        assertNull(testRoute { null }.currentPcAudioOutput())
        assertNull(testRoute { throw SecurityException() }.currentPcAudioOutput())
    }

    private fun testRoute(read: () -> AudioDeviceInfo?) = object : AudioRouting {
        override fun getRoutedDevice() = read()
        override fun getPreferredDevice(): AudioDeviceInfo? = error("Only the actual route can be used")
        override fun setPreferredDevice(deviceInfo: AudioDeviceInfo?): Boolean = error("The route is read-only")
        override fun addOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener, handler: Handler?) = Unit
        override fun removeOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener) = Unit
    }
}
