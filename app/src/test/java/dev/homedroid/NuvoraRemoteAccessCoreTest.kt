package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NuvoraRemoteAccessCoreTest {
    @Test fun serveModesAreOnlyOffTailnetAndFunnel() {
        assertTrue(NuvoraRemoteAccessCore.isValidServe("off"))
        assertTrue(NuvoraRemoteAccessCore.isValidServe("tailnet"))
        assertTrue(NuvoraRemoteAccessCore.isValidServe("funnel"))
        assertFalse(NuvoraRemoteAccessCore.isValidServe("publico"))
        assertFalse(NuvoraRemoteAccessCore.isValidServe("Funnel"))
        assertFalse(NuvoraRemoteAccessCore.isValidServe(""))
        assertFalse(NuvoraRemoteAccessCore.isValidServe(null))
    }

    @Test fun publicUrlNeedsFunnelAndRunning() {
        val url = "https://homedroid.tail1234.ts.net"
        assertEquals(url, NuvoraRemoteAccessCore.publicUrl("funnel", "Running", url))
        assertNull(NuvoraRemoteAccessCore.publicUrl("tailnet", "Running", url))
        assertNull(NuvoraRemoteAccessCore.publicUrl("off", "Running", url))
        assertNull(NuvoraRemoteAccessCore.publicUrl("funnel", "NeedsLogin", url))
        assertNull(NuvoraRemoteAccessCore.publicUrl("funnel", "Stopped", url))
        assertNull(NuvoraRemoteAccessCore.publicUrl("funnel", "Running", null))
        assertNull(NuvoraRemoteAccessCore.publicUrl("funnel", "Running", "  "))
    }

    @Test fun loginRequiredFollowsTheAuthUrl() {
        assertTrue(NuvoraRemoteAccessCore.loginRequired("https://login.tailscale.com/a/1"))
        assertFalse(NuvoraRemoteAccessCore.loginRequired(""))
        assertFalse(NuvoraRemoteAccessCore.loginRequired("   "))
        assertFalse(NuvoraRemoteAccessCore.loginRequired(null))
    }

    @Test fun disabledModuleReportsStoppedWithNoUrlOrLogin() {
        val status = JSONObject().put("state", "Running")
            .put("authUrl", "https://login.tailscale.com/a/1")
            .put("serveUrl", "https://homedroid.tail1234.ts.net")
        val res = NuvoraRemoteAccessCore.response(false, "funnel", "homedroid", status)
        assertFalse(res.getBoolean("tailscaleEnabled"))
        assertEquals("funnel", res.getString("serve"))
        assertEquals("homedroid", res.getString("hostname"))
        assertTrue(res.isNull("publicUrl"))
        assertEquals("Stopped", res.getString("state"))
        assertTrue(res.isNull("authUrl"))
        assertFalse(res.getBoolean("loginRequired"))
    }

    @Test fun funnelRunningExposesThePublicUrl() {
        val status = JSONObject().put("state", "Running").put("authUrl", "")
            .put("serveUrl", "https://homedroid.tail1234.ts.net")
        val res = NuvoraRemoteAccessCore.response(true, "funnel", "homedroid", status)
        assertTrue(res.getBoolean("tailscaleEnabled"))
        assertEquals("https://homedroid.tail1234.ts.net", res.getString("publicUrl"))
        assertEquals("Running", res.getString("state"))
        assertTrue(res.isNull("authUrl"))
        assertFalse(res.getBoolean("loginRequired"))
    }

    @Test fun tailnetRunningHasNoPublicUrl() {
        val status = JSONObject().put("state", "Running").put("authUrl", "")
            .put("serveUrl", "https://homedroid.tail1234.ts.net")
        val res = NuvoraRemoteAccessCore.response(true, "tailnet", "homedroid", status)
        assertTrue(res.isNull("publicUrl"))
        assertEquals("Running", res.getString("state"))
    }

    @Test fun needsLoginExposesTheAuthUrl() {
        val status = JSONObject().put("state", "NeedsLogin")
            .put("authUrl", "https://login.tailscale.com/a/1a2b3c")
        val res = NuvoraRemoteAccessCore.response(true, "off", "homedroid", status)
        assertEquals("NeedsLogin", res.getString("state"))
        assertEquals("https://login.tailscale.com/a/1a2b3c", res.getString("authUrl"))
        assertTrue(res.getBoolean("loginRequired"))
        assertTrue(res.isNull("publicUrl"))
    }

    @Test fun emptyStateFallsBackToStopped() {
        val res = NuvoraRemoteAccessCore.response(true, "off", "homedroid", JSONObject())
        assertEquals("Stopped", res.getString("state"))
        assertTrue(res.isNull("publicUrl"))
        assertTrue(res.isNull("authUrl"))
        assertFalse(res.getBoolean("loginRequired"))
    }
}
