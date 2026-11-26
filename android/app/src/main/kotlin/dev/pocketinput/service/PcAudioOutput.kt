package dev.pocketinput.service

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.os.Build
import androidx.annotation.StringRes
import dev.pocketinput.R

internal data class PcAudioOutput(@StringRes val label: Int, val name: String? = null) {
    companion object {
        fun describe(type: Int, phoneModel: String? = null, productName: () -> CharSequence?): PcAudioOutput? {
            val label = when (type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> return PcAudioOutput(R.string.pc_audio_output_speaker)
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> return PcAudioOutput(R.string.pc_audio_output_earpiece)
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET -> R.string.pc_audio_output_wired
                AudioDeviceInfo.TYPE_BLE_HEADSET -> R.string.pc_audio_output_bluetooth_headset
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_HEARING_AID,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                AudioDeviceInfo.TYPE_BLE_BROADCAST -> R.string.pc_audio_output_bluetooth
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> R.string.pc_audio_output_usb
                AudioDeviceInfo.TYPE_HDMI,
                AudioDeviceInfo.TYPE_HDMI_ARC,
                AudioDeviceInfo.TYPE_HDMI_EARC -> R.string.pc_audio_output_hdmi
                else -> R.string.pc_audio_output_other
            }
            val name = try {
                productName()?.toString()
                    ?.takeUnless { it == phoneModel }
                    ?.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
                    ?.trim()?.take(96)?.dropLastWhile(Char::isHighSurrogate)?.takeIf(String::isNotBlank)
            } catch (_: RuntimeException) {
                null
            }
            return if (label == R.string.pc_audio_output_other && name == null) null else PcAudioOutput(label, name)
        }
    }
}

internal fun AudioRouting.currentPcAudioOutput(): PcAudioOutput? = try {
    routedDevice?.let { device ->
        // Android may return the phone model as a fallback for an unnamed external device.
        PcAudioOutput.describe(device.type, Build.MODEL) { device.productName }
    }
} catch (_: RuntimeException) {
    null
}
