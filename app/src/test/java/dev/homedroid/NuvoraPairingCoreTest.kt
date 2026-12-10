package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class NuvoraPairingCoreTest {
    private val token = "0123456789abcdef".repeat(4)

    @Test fun tokenFormatAccepts32BytesHexAndRejectsTheRest() {
        assertTrue(NuvoraPairingCore.isValidTokenFormat(token))
        assertFalse(NuvoraPairingCore.isValidTokenFormat(""))
        assertFalse(NuvoraPairingCore.isValidTokenFormat("0123456789abcdef"))
        assertFalse(NuvoraPairingCore.isValidTokenFormat(token + "00"))
        assertFalse(NuvoraPairingCore.isValidTokenFormat(token.dropLast(1) + "g"))
        assertFalse(NuvoraPairingCore.isValidTokenFormat(token.uppercase()))
    }

    @Test fun expiryBoundaryIsExpiredAtTheExactMillisecond() {
        assertTrue(NuvoraPairingCore.isExpired(1000L, 1000L))
        assertTrue(NuvoraPairingCore.isExpired(999L, 1000L))
        assertFalse(NuvoraPairingCore.isExpired(1001L, 1000L))
    }

    @Test fun metaKeyPrefixesTheHash() {
        assertEquals("pairing:abc123", NuvoraPairingCore.metaKey("abc123"))
    }

    @Test fun payloadRoundTripsWithPortAndWithout() {
        for (baseUrl in listOf("http://192.168.0.10:8800", "http://192.168.0.10", "https://nuvora.example.com")) {
            val payload = NuvoraPairingCore.buildPairPayload(baseUrl, token)
            assertEquals(baseUrl to token, NuvoraPairingCore.parsePairPayload(payload))
        }
    }

    @Test fun payloadRejectsWrongSchemeAndMalformedParams() {
        assertNull(NuvoraPairingCore.parsePairPayload("https://example.com/pair?u=http%3A%2F%2Fx&t=$token"))
        assertNull(NuvoraPairingCore.parsePairPayload("nuvora://pair"))
        assertNull(NuvoraPairingCore.parsePairPayload("nuvora://pair?u=http%3A%2F%2Fx"))
        assertNull(NuvoraPairingCore.parsePairPayload("nuvora://pair?t=$token"))
        assertNull(NuvoraPairingCore.parsePairPayload("nuvora://pair?u=http%3A%2F%2Fx&t=curto"))
        assertNull(NuvoraPairingCore.parsePairPayload("nuvora://pair?u=&t=$token"))
        assertNull(NuvoraPairingCore.parsePairPayload("nuvora://other?u=http%3A%2F%2Fx&t=$token"))
    }

    @Test fun payloadIgnoresExtraParams() {
        val payload = NuvoraPairingCore.buildPairPayload("http://192.168.0.10:8800", token) + "&x=1"
        assertEquals("http://192.168.0.10:8800" to token, NuvoraPairingCore.parsePairPayload(payload))
    }
}
