package dev.pocketinput.agent

internal object PcAudioWire {
    const val CONTROL = 0x40
    const val STATUS = 0x41
    const val AUDIO = 0x42
    const val DESKTOP_COMMAND = 0x43

    const val OFFER = 1
    const val CANCEL = 2
    const val SNIP = 3

    const val STOP = 0
    const val START = 1
    const val KEEP = 2
    const val ACCEPT = 3
    const val DECLINE = 4
    const val PLAYING = 5
    const val SILENCE = 6
    const val SNIP_FAILED = 7
    const val PLAYBACK_FAILED = 8

    const val FIRST_DESKTOP_ID = 0x8000

    fun DesktopLink.audioControl(action: Int, id: Int): Boolean {
        if (id !in 1..0xFFFF || action !in STOP..PLAYBACK_FAILED ||
            (action > KEEP && audioGrantScope == null)
        ) return false
        return send(CONTROL, AgentWire.bytes(action, id, id shr 8))
    }
}
