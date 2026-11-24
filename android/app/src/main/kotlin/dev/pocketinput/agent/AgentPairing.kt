package dev.pocketinput.agent

internal object PairingCode {
    private const val PREFIX = "pocketinput:pair:v1:"
    private val qr = Regex("[0-9a-f]{32}")
    private val compact = Regex("[0-9a-fA-F]{32}")
    private val grouped = Regex("[0-9a-fA-F]{4}( [0-9a-fA-F]{4}){7}")

    fun fromQr(text: String): ByteArray? =
        if (text.startsWith(PREFIX) && text.length == PREFIX.length + 32) {
            text.substring(PREFIX.length).takeIf(qr::matches)?.let(::decode)
        } else null

    fun fromManual(text: String): ByteArray? = when {
        compact.matches(text) -> decode(text)
        grouped.matches(text) -> decode(text.replace(" ", ""))
        else -> null
    }

    private fun decode(hex: String): ByteArray = ByteArray(16) { index ->
        val start = index * 2
        hex.substring(start, start + 2).toInt(16).toByte()
    }
}

internal class AgentPairing(private val clock: () -> Long) {
    class Candidate internal constructor(
        private val key: ByteArray,
        internal val expiresAt: Long,
    ) {
        internal var stagedPeer: String? = null
            private set
        fun copyKey() = key.copyOf()
        internal fun stage(peer: String, save: (ByteArray) -> Boolean): Boolean {
            if (stagedPeer == peer) return true
            if (!save(key)) return false
            stagedPeer = peer
            return true
        }
        internal fun clear() = key.fill(0)
    }

    var pending: Candidate? = null
        private set

    fun begin(key: ByteArray) {
        require(key.size == 16)
        clear()
        pending = Candidate(key.copyOf(), clock() + TIMEOUT_MS)
    }

    fun stage(candidate: Candidate, peer: String, save: (ByteArray) -> Boolean): Boolean =
        current(candidate) && candidate.stage(peer, save)

    fun confirm(candidate: Candidate, peer: String, promote: () -> Boolean): Boolean {
        if (!current(candidate) || candidate.stagedPeer != peer || !promote()) return false
        clear()
        return true
    }

    fun expire(): Boolean {
        val candidate = pending ?: return false
        if (clock() < candidate.expiresAt) return false
        clear()
        return true
    }

    fun clear() {
        pending?.clear()
        pending = null
    }

    private fun current(candidate: Candidate): Boolean = pending === candidate && clock() < candidate.expiresAt

    companion object {
        const val TIMEOUT_MS = 180_000L
    }
}

internal class PairingRecovery {
    var primaryFirst = false
        private set
    private var missedOnce = false

    fun missed(staged: Boolean): Boolean {
        primaryFirst = staged
        missedOnce = !missedOnce
        return !missedOnce
    }

    fun authenticated() {
        missedOnce = false
    }

    fun reset() {
        primaryFirst = false
        missedOnce = false
    }
}
