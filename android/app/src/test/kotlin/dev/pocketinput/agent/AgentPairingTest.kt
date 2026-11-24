package dev.pocketinput.agent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPairingTest {
    @Test
    fun qrRequiresTheExactVersionedLowercasePayload() {
        val hex = "000102030405060708090a0b0c0d0e0f"
        val payload = "pocketinput:pair:v1:$hex"
        val key = ByteArray(16) { it.toByte() }
        assertArrayEquals(key, PairingCode.fromQr(payload))
        assertNull(PairingCode.fromQr(hex))
        assertNull(PairingCode.fromQr(payload.uppercase()))
        assertNull(PairingCode.fromQr("pocketinput:pair:v1:${hex.uppercase()}"))
        assertNull(PairingCode.fromQr(payload.replace(":v1:", ":v2:")))
        assertNull(PairingCode.fromQr("$payload\n"))
    }

    @Test
    fun manualUsesTheSameKeyAndStrictAsciiGroups() {
        val key = ByteArray(16) { it.toByte() }
        assertArrayEquals(key, PairingCode.fromManual("0001 0203 0405 0607 0809 0A0B 0C0D 0E0F"))
        assertArrayEquals(key, PairingCode.fromManual("000102030405060708090A0B0C0D0E0F"))
        assertNull(PairingCode.fromManual("0001-0203-0405-0607-0809-0A0B-0C0D-0E0F"))
        assertNull(PairingCode.fromManual("0001\t0203 0405 0607 0809 0A0B 0C0D 0E0F"))
        assertNull(PairingCode.fromManual("０００１ 0203 0405 0607 0809 0A0B 0C0D 0E0F"))
    }

    @Test
    fun stagedCandidateSurvivesARetryWithoutReplacingThePrimary() {
        var now = 100L
        val pairing = AgentPairing { now }
        val old = ByteArray(16) { 10 }
        val replacement = ByteArray(16) { 20 }
        var primary = old
        var stageWrites = 0
        var staged: ByteArray? = null
        pairing.begin(replacement)
        val candidate = checkNotNull(pairing.pending)
        assertFalse(pairing.confirm(candidate, "AA") { error("No promotion before staging") })

        fun stage(key: ByteArray): Boolean {
            staged = key.copyOf()
            stageWrites++
            return true
        }

        assertTrue(pairing.stage(candidate, "AA", ::stage))
        now += 1_000
        assertTrue(pairing.stage(candidate, "AA", ::stage))
        assertEquals(1, stageWrites)
        assertFalse(pairing.confirm(candidate, "unrelated") { error("Stage promoted from an unrelated address") })
        assertArrayEquals(old, primary)
        assertFalse(pairing.confirm(candidate, "AA") { false })
        assertArrayEquals(old, primary)
        assertTrue(pairing.confirm(candidate, "AA") {
            primary = checkNotNull(staged)
            true
        })
        assertArrayEquals(replacement, primary)
        assertNull(pairing.pending)
    }

    @Test
    fun recoveryAlternatesBeforeChargingAnAuthenticationFailure() {
        val recovery = PairingRecovery()
        assertFalse(recovery.primaryFirst)
        assertFalse(recovery.missed(staged = true))
        assertTrue(recovery.primaryFirst)
        assertTrue(recovery.missed(staged = false))
        assertFalse(recovery.primaryFirst)
        assertFalse(recovery.missed(staged = true))
        recovery.authenticated()
        assertTrue(recovery.primaryFirst)
        assertFalse(recovery.missed(staged = false))
    }

    @Test
    fun canceledAndExpiredCandidatesCannotStageOrPromote() {
        var now = 100L
        val pairing = AgentPairing { now }
        pairing.begin(ByteArray(16) { 1 })
        val canceled = checkNotNull(pairing.pending)
        pairing.clear()
        assertFalse(pairing.stage(canceled, "AA") { error("Canceled candidate staged") })

        pairing.begin(ByteArray(16) { 2 })
        val expired = checkNotNull(pairing.pending)
        assertTrue(pairing.stage(expired, "AA") { true })
        now += AgentPairing.TIMEOUT_MS
        assertFalse(pairing.confirm(expired, "AA") { error("Expired candidate promoted") })
        assertTrue(pairing.expire())
        assertNull(pairing.pending)
    }
}
