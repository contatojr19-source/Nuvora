package dev.nuvora.mobile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAccessCoreTest {

    // --- normalizeAddress ---------------------------------------------------

    @Test fun normalizeKeepsFullLocalAddress() {
        assertEquals("http://192.168.1.30:8800", RemoteAccessCore.normalizeAddress("http://192.168.1.30:8800"))
    }

    @Test fun normalizeAddsHttpWhenSchemeIsMissing() {
        assertEquals("http://192.168.1.30:8800", RemoteAccessCore.normalizeAddress("192.168.1.30:8800"))
        assertEquals("http://192.168.1.30", RemoteAccessCore.normalizeAddress("192.168.1.30"))
    }

    @Test fun normalizeAddsHttpsForTsNetWithoutScheme() {
        assertEquals(
            "https://homedroid.taila3598c.ts.net",
            RemoteAccessCore.normalizeAddress("homedroid.taila3598c.ts.net"),
        )
    }

    @Test fun normalizeStripsTrailingSlashAndKeepsHttps() {
        assertEquals(
            "https://homedroid.taila3598c.ts.net",
            RemoteAccessCore.normalizeAddress("https://homedroid.taila3598c.ts.net/"),
        )
    }

    @Test fun normalizeRejectsPathAndBadScheme() {
        assertNull(RemoteAccessCore.normalizeAddress("http://192.168.1.30:8800/nuvora"))
        assertNull(RemoteAccessCore.normalizeAddress("ftp://192.168.1.30:8800"))
        assertNull(RemoteAccessCore.normalizeAddress(""))
        assertNull(RemoteAccessCore.normalizeAddress("   "))
        assertNull(RemoteAccessCore.normalizeAddress("http://"))
    }

    @Test fun normalizeTrimsWhitespace() {
        assertEquals("http://10.0.0.5:8800", RemoteAccessCore.normalizeAddress("  http://10.0.0.5:8800  "))
    }

    // --- isLocalAddress / classifyAddress ------------------------------------

    @Test fun localRangesAreLocal() {
        assertTrue(RemoteAccessCore.isLocalAddress("http://192.168.1.30:8800"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://192.168.0.1"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://10.0.0.5:8800"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://10.255.255.1"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://172.16.0.9:8800"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://172.31.255.254"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://localhost:8800"))
        assertTrue(RemoteAccessCore.isLocalAddress("http://127.0.0.1:8800"))
        assertTrue(RemoteAccessCore.isLocalAddress("192.168.1.30:8800"))
    }

    @Test fun publicAddressesAreNotLocal() {
        assertFalse(RemoteAccessCore.isLocalAddress("https://homedroid.taila3598c.ts.net"))
        assertFalse(RemoteAccessCore.isLocalAddress("https://8.8.8.8"))
        assertFalse(RemoteAccessCore.isLocalAddress("http://172.32.0.1"))
        assertFalse(RemoteAccessCore.isLocalAddress("http://172.15.0.1"))
        assertFalse(RemoteAccessCore.isLocalAddress("http://192.169.1.1"))
        assertFalse(RemoteAccessCore.isLocalAddress(null))
        assertFalse(RemoteAccessCore.isLocalAddress("not an address"))
    }

    @Test fun classifyDistinguishesLocalRemoteInvalid() {
        assertEquals(
            RemoteAccessCore.AddressKind.LOCAL,
            RemoteAccessCore.classifyAddress("http://192.168.1.30:8800"),
        )
        assertEquals(
            RemoteAccessCore.AddressKind.REMOTE,
            RemoteAccessCore.classifyAddress("https://homedroid.taila3598c.ts.net"),
        )
        assertEquals(RemoteAccessCore.AddressKind.INVALID, RemoteAccessCore.classifyAddress(null))
        assertEquals(RemoteAccessCore.AddressKind.INVALID, RemoteAccessCore.classifyAddress("ht!tp://x"))
    }

    // --- buildPublicUrl / tailnet / hostname ---------------------------------

    @Test fun buildPublicUrlFromHostnameAndTailnet() {
        assertEquals(
            "https://homedroid.taila3598c.ts.net",
            RemoteAccessCore.buildPublicUrl("homedroid", "taila3598c.ts.net"),
        )
        assertEquals(
            "https://homedroid.taila3598c.ts.net",
            RemoteAccessCore.buildPublicUrl("homedroid", "taila3598c"),
        )
    }

    @Test fun buildPublicUrlRejectsEmptyOrDirtyParts() {
        assertNull(RemoteAccessCore.buildPublicUrl("", "taila3598c.ts.net"))
        assertNull(RemoteAccessCore.buildPublicUrl("homedroid", ""))
        assertNull(RemoteAccessCore.buildPublicUrl("ho/me", "taila3598c.ts.net"))
        assertNull(RemoteAccessCore.buildPublicUrl("homedroid", "tail/net"))
    }

    @Test fun tailnetAndHostnameFromPublicUrl() {
        val url = "https://homedroid.taila3598c.ts.net"
        assertEquals("taila3598c.ts.net", RemoteAccessCore.tailnetFromPublicUrl(url))
        assertEquals("homedroid", RemoteAccessCore.hostnameFromPublicUrl(url))
        assertNull(RemoteAccessCore.tailnetFromPublicUrl("https://example.com"))
        assertNull(RemoteAccessCore.hostnameFromPublicUrl("https://example.com"))
        assertNull(RemoteAccessCore.tailnetFromPublicUrl(null))
    }

    // --- orderAttempts ---------------------------------------------------------

    @Test fun orderAttemptsLocalFirstByDefault() {
        val attempts = RemoteAccessCore.orderAttempts(
            "http://192.168.1.30:8800",
            "https://homedroid.taila3598c.ts.net",
            null,
        )
        assertEquals(
            listOf(
                "local" to "http://192.168.1.30:8800",
                "remote" to "https://homedroid.taila3598c.ts.net",
            ),
            attempts,
        )
    }

    @Test fun orderAttemptsRemoteFirstWhenItWorkedLast() {
        val attempts = RemoteAccessCore.orderAttempts(
            "http://192.168.1.30:8800",
            "https://homedroid.taila3598c.ts.net",
            "remote",
        )
        assertEquals("remote", attempts.first().first)
        assertEquals("local", attempts.last().first)
    }

    @Test fun orderAttemptsSkipsMissingAndDuplicates() {
        assertEquals(
            listOf("local" to "http://192.168.1.30:8800"),
            RemoteAccessCore.orderAttempts("192.168.1.30:8800", null, null),
        )
        assertEquals(
            listOf("local" to "http://192.168.1.30:8800"),
            RemoteAccessCore.orderAttempts(
                "http://192.168.1.30:8800",
                "http://192.168.1.30:8800",
                null,
            ),
        )
        assertTrue(RemoteAccessCore.orderAttempts(null, null, null).isEmpty())
    }

    // --- parseStatus / publicUrlOf ---------------------------------------------

    private fun funnelJson() = JSONObject(
        """{"tailscaleEnabled":true,"serve":"funnel","hostname":"homedroid","publicUrl":"https://homedroid.taila3598c.ts.net","state":"Running","authUrl":null,"loginRequired":false}""",
    )

    @Test fun parseStatusFunnel() {
        val status = RemoteAccessCore.parseStatus(funnelJson())
        assertTrue(status.tailscaleEnabled)
        assertEquals("funnel", status.serve)
        assertEquals("homedroid", status.hostname)
        assertEquals("https://homedroid.taila3598c.ts.net", status.publicUrl)
        assertEquals("Running", status.state)
        assertNull(status.authUrl)
        assertFalse(status.loginRequired)
        assertEquals("taila3598c.ts.net", status.tailnet)
        assertTrue(status.isPublic)
    }

    @Test fun parseStatusOffWithLoginRequired() {
        val status = RemoteAccessCore.parseStatus(
            JSONObject(
                """{"tailscaleEnabled":true,"serve":"off","hostname":"homedroid","publicUrl":null,"state":"NeedsLogin","authUrl":"https://login.tailscale.com/a/abc","loginRequired":true}""",
            ),
        )
        assertEquals("off", status.serve)
        assertNull(status.publicUrl)
        assertNull(status.tailnet)
        assertEquals("NeedsLogin", status.state)
        assertEquals("https://login.tailscale.com/a/abc", status.authUrl)
        assertTrue(status.loginRequired)
        assertFalse(status.isPublic)
    }

    @Test fun parseStatusDefaultsMissingFields() {
        val status = RemoteAccessCore.parseStatus(JSONObject("{}"))
        assertFalse(status.tailscaleEnabled)
        assertEquals("off", status.serve)
        assertEquals("", status.hostname)
        assertNull(status.publicUrl)
        assertFalse(status.loginRequired)
        assertFalse(status.isPublic)
    }

    @Test fun publicUrlOfUsesServerUrlWhenFunnel() {
        assertEquals(
            "https://homedroid.taila3598c.ts.net",
            RemoteAccessCore.publicUrlOf(RemoteAccessCore.parseStatus(funnelJson())),
        )
    }

    @Test fun publicUrlOfBuildsFromHostnameAndTailnet() {
        val status = RemoteAccessStatus(
            tailscaleEnabled = true,
            serve = "funnel",
            hostname = "homedroid",
            publicUrl = null,
            state = "Running",
            authUrl = null,
            loginRequired = false,
            tailnet = "taila3598c.ts.net",
        )
        assertEquals("https://homedroid.taila3598c.ts.net", RemoteAccessCore.publicUrlOf(status))
    }

    @Test fun publicUrlOfIsNullWhenNotFunnel() {
        val status = RemoteAccessCore.parseStatus(
            JSONObject(
                """{"tailscaleEnabled":true,"serve":"tailnet","hostname":"homedroid","publicUrl":null,"state":"Running","loginRequired":false}""",
            ),
        )
        assertNull(RemoteAccessCore.publicUrlOf(status))
    }
}
