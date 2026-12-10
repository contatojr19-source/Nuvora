package dev.nuvora.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCoreTest {

    @Test fun buildPairUriRoundTrip() {
        val uri = PairingCore.buildPairUri("http://192.168.1.5:8800", "abc123token")
        assertEquals("nuvora://pair?u=http%3A%2F%2F192.168.1.5%3A8800&t=abc123token", uri)
        val parsed = PairingCore.parsePairUri(uri)
        assertEquals(PairingCore.PairingInfo("http://192.168.1.5:8800", "abc123token"), parsed)
    }

    @Test fun parsePairUriWithoutPort() {
        val parsed = PairingCore.parsePairUri("nuvora://pair?u=https%3A%2F%2Fexemplo.com&t=tok-1_2")
        assertEquals(PairingCore.PairingInfo("https://exemplo.com", "tok-1_2"), parsed)
    }

    @Test fun parsePairUriRejectsWrongScheme() {
        assertNull(PairingCore.parsePairUri("https://pair?u=http%3A%2F%2Fh&t=abc"))
        assertNull(PairingCore.parsePairUri("nuvora://other?u=http%3A%2F%2Fh&t=abc"))
    }

    @Test fun parsePairUriRejectsMissingToken() {
        assertNull(PairingCore.parsePairUri("nuvora://pair?u=http%3A%2F%2F192.168.1.5%3A8800"))
    }

    @Test fun parsePairUriRejectsMissingAddress() {
        assertNull(PairingCore.parsePairUri("nuvora://pair?t=abc123"))
    }

    @Test fun parsePairUriRejectsInvalidAddress() {
        assertNull(PairingCore.parsePairUri("nuvora://pair?u=ftp%3A%2F%2Fh&t=abc123"))
        assertNull(PairingCore.parsePairUri("nuvora://pair?u=nao-url&t=abc123"))
    }

    @Test fun parsePairUriRejectsTokenWithSpace() {
        assertNull(PairingCore.parsePairUri("nuvora://pair?u=http%3A%2F%2Fh&t=ab%20c"))
    }

    @Test fun parsePairLinkWithPort() {
        val parsed = PairingCore.parsePairLink("https://192.168.1.5:8800/nuvora/pair?t=abc123")
        assertEquals(PairingCore.PairingInfo("https://192.168.1.5:8800", "abc123"), parsed)
    }

    @Test fun parsePairLinkWithoutPort() {
        val parsed = PairingCore.parsePairLink("http://192.168.1.5/nuvora/pair?t=abc123")
        assertEquals(PairingCore.PairingInfo("http://192.168.1.5", "abc123"), parsed)
    }

    @Test fun parsePairLinkRejectsWrongPath() {
        assertNull(PairingCore.parsePairLink("https://192.168.1.5/nuvora/login?t=abc123"))
        assertNull(PairingCore.parsePairLink("https://192.168.1.5/outro/pair?t=abc123"))
    }

    @Test fun parsePairLinkRejectsMissingToken() {
        assertNull(PairingCore.parsePairLink("https://192.168.1.5/nuvora/pair"))
    }

    @Test fun isValidToken() {
        assertTrue(PairingCore.isValidToken("abcdef0123456789"))
        assertTrue(PairingCore.isValidToken("tok-1_2"))
        assertFalse(PairingCore.isValidToken(""))
        assertFalse(PairingCore.isValidToken("com espaço"))
        assertFalse(PairingCore.isValidToken("com/slash"))
    }

    @Test fun normalizeBaseUrl() {
        assertEquals("http://192.168.1.5:8800", PairingCore.normalizeBaseUrl("http://192.168.1.5:8800/"))
        assertEquals("https://exemplo.com", PairingCore.normalizeBaseUrl("https://exemplo.com"))
        assertNull(PairingCore.normalizeBaseUrl("ftp://exemplo.com"))
        assertNull(PairingCore.normalizeBaseUrl("http://192.168.1.5:8800/nuvora"))
        assertNull(PairingCore.normalizeBaseUrl("sem-esquema"))
    }
}
