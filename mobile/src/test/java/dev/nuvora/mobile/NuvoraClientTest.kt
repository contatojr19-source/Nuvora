package dev.nuvora.mobile

import java.io.ByteArrayInputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NuvoraClientTest {

    private class FakeTransport : HttpTransport {
        var handler: (method: String, path: String, headers: Map<String, String>, body: ByteArray?) -> RawResponse =
            { _, _, _, _ -> error("no handler set") }
        var lastMethod: String? = null
        var lastPath: String? = null
        var lastHeaders: Map<String, String> = emptyMap()
        var lastBody: ByteArray? = null

        override fun request(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): RawResponse {
            lastMethod = method
            lastPath = path
            lastHeaders = headers
            lastBody = bodyBytes
            return handler(method, path, headers, bodyBytes)
        }

        override fun requestStream(method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray?): StreamResponse {
            val raw = request(method, path, headers, bodyBytes)
            return StreamResponse(raw.status, raw.headers, ByteArrayInputStream(raw.body))
        }
    }

    private fun jsonResponse(status: Int, json: String, headers: Map<String, List<String>> = emptyMap()): RawResponse =
        RawResponse(status, headers, json.toByteArray(Charsets.UTF_8))

    private fun userJson(id: String = "u1") = """{"id":"$id","name":"Zé","email":"ze@exemplo.com","role":"admin","quotaBytes":0,"usedBytes":123,"disabled":false,"createdAt":1000,"updatedAt":2000}"""

    @Test fun loginReadsTokenFromSetCookieAndSendsBearerAfterwards() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, path, headers, _ ->
            when (path) {
                "/api/nuvora/login" -> jsonResponse(
                    200, """{"ok":true,"user":${userJson()}}""",
                    mapOf("set-cookie" to listOf("nuvora_session=tok123; Max-Age=2592000; Path=/api/nuvora; HttpOnly; SameSite=Strict")),
                )
                "/api/nuvora/me" -> {
                    assertEquals("Bearer tok123", headers["Authorization"])
                    assertEquals("1", headers["X-Homedroid-Request"])
                    jsonResponse(200, userJson())
                }
                else -> error("unexpected path $path")
            }
        }
        val user = client.login("ze@exemplo.com", "senha-forte")
        assertEquals("u1", user.id)
        assertEquals("admin", user.role)
        assertTrue(user.isAdmin)
        assertTrue(user.hasUnlimitedQuota)
        // O login manda JSON com o e-mail.
        assertTrue(transport.lastBody!!.toString(Charsets.UTF_8).contains("\"email\":\"ze@exemplo.com\""))
        val me = client.me()
        assertEquals("ze@exemplo.com", me.email)
    }

    @Test fun loginWithoutSessionCookieThrows() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ -> jsonResponse(200, """{"ok":true,"user":${userJson()}}""") }
        try {
            client.login("ze@exemplo.com", "senha-forte")
            fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("cookie de sessão"))
        }
    }

    @Test fun loginWithWrongPasswordThrows401() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ ->
            jsonResponse(401, """{"error":"Invalid email or password","code":"INVALID_CREDENTIALS"}""")
        }
        val e = assertThrowsNuvora { client.login("ze@exemplo.com", "errada") }
        assertEquals(401, e.status)
        assertEquals("INVALID_CREDENTIALS", e.code)
        assertTrue(e.isAuthError)
    }

    @Test fun statusParses() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800/", transport)
        transport.handler = { _, path, _, _ ->
            assertEquals("/api/nuvora/status", path)
            jsonResponse(200, """{"setupDone":true,"serverName":"MXQ 5G","version":"1.2.0"}""")
        }
        val status = client.status()
        assertTrue(status.setupDone)
        assertEquals("MXQ 5G", status.serverName)
        assertEquals("1.2.0", status.version)
    }

    @Test fun listFilesParsesFilesAndParent() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, path, _, _ ->
            assertTrue(path.startsWith("/api/nuvora/files?"))
            assertTrue(path.contains("parentId=pasta1"))
            assertTrue(path.contains("favorites=1"))
            assertTrue(path.contains("limit=50"))
            jsonResponse(200, """{"files":[
                {"id":"f1","name":"Fotos","kind":"folder","sizeBytes":0,"mime":null,"sha256":null,"modified":3000,"createdAt":1000,"trashedAt":null,"shared":false,"favorite":false},
                {"id":"f2","name":"foto.jpg","kind":"file","sizeBytes":2048,"mime":"image/jpeg","sha256":"abc","modified":4000,"createdAt":2000,"trashedAt":null,"shared":true,"favorite":true}
            ],"parent":{"id":"pasta1","name":"Raiz","kind":"folder","sizeBytes":0,"mime":null,"sha256":null,"modified":3000,"createdAt":1000,"trashedAt":null,"shared":false,"favorite":false}}""")
        }
        val list = client.listFiles(parentId = "pasta1", favorites = true, limit = 50)
        assertEquals(2, list.files.size)
        assertTrue(list.files[0].isFolder)
        assertEquals("foto.jpg", list.files[1].name)
        assertEquals("image/jpeg", list.files[1].mime)
        assertTrue(list.files[1].shared)
        assertTrue(list.files[1].favorite)
        assertEquals("pasta1", list.parent!!.id)
        assertNull(list.files[0].mime)
        assertNull(list.files[0].trashedAt)
    }

    @Test fun uploadChunkOffsetMismatchCarriesServerOffset() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        client.setToken("tok123")
        transport.handler = { method, path, headers, _ ->
            assertEquals("PATCH", method)
            assertEquals("/api/nuvora/upload/up1", path)
            assertEquals("0", headers["Upload-Offset"])
            assertEquals("1.0.0", headers["Tus-Resumable"])
            jsonResponse(
                409, """{"error":"Offset mismatch","code":"OFFSET_MISMATCH"}""",
                mapOf("upload-offset" to listOf("1048576")),
            )
        }
        val e = assertThrowsNuvora { client.uploadChunk("up1", 0L, ByteArray(1024)) }
        assertEquals(409, e.status)
        assertEquals("OFFSET_MISMATCH", e.code)
        assertEquals(1048576L, e.serverOffset)
    }

    @Test fun rateLimit429CarriesRetryAfter() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ ->
            jsonResponse(
                429, """{"error":"Too many attempts. Try again in 120 seconds.","code":"RATE_LIMITED","retryAfter":120}""",
                mapOf("retry-after" to listOf("120")),
            )
        }
        val e = assertThrowsNuvora { client.status() }
        assertEquals(429, e.status)
        assertEquals("RATE_LIMITED", e.code)
        assertEquals(120L, e.retryAfterSeconds)
    }

    @Test fun genericErrorParsesCodeAndMessage() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ ->
            jsonResponse(404, """{"error":"File not found","code":"NOT_FOUND"}""")
        }
        val e = assertThrowsNuvora { client.getFile("inexistente") }
        assertEquals(404, e.status)
        assertEquals("NOT_FOUND", e.code)
        assertEquals("File not found", e.message)
        assertNull(e.retryAfterSeconds)
        assertNull(e.serverOffset)
    }

    @Test fun createUploadParsesSession() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        client.setToken("tok123")
        transport.handler = { method, path, _, body ->
            assertEquals("POST", method)
            assertEquals("/api/nuvora/upload/create", path)
            val json = JSONObject(body!!.toString(Charsets.UTF_8))
            assertEquals("foto.jpg", json.getString("filename"))
            assertEquals(2048L, json.getLong("totalBytes"))
            jsonResponse(201, """{"uploadId":"up1","offset":0,"totalBytes":2048}""")
        }
        val session = client.createUpload("foto.jpg", null, 2048L)
        assertEquals("up1", session.uploadId)
        assertEquals(0L, session.offset)
        assertEquals(2048L, session.totalBytes)
    }

    @Test fun headUploadReadsOffsetFromHeaders() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { method, _, _, _ ->
            assertEquals("HEAD", method)
            RawResponse(
                200,
                mapOf("upload-offset" to listOf("1048576"), "upload-length" to listOf("2097152")),
                ByteArray(0),
            )
        }
        val session = client.headUpload("up1")
        assertEquals("up1", session.uploadId)
        assertEquals(1048576L, session.offset)
        assertEquals(2097152L, session.totalBytes)
    }

    @Test fun downloadStreamsBodyWithoutLoadingIt() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { method, path, headers, _ ->
            assertEquals("GET", method)
            assertEquals("/api/nuvora/files/f2/download?inline=1", path)
            assertEquals("bytes=0-99", headers["Range"])
            jsonResponse(206, "conteudo-do-arquivo", mapOf("content-range" to listOf("bytes 0-99/1000")))
        }
        val result = client.download("f2", range = "bytes=0-99", inline = true)
        assertEquals(206, result.status)
        assertEquals("bytes 0-99/1000", result.contentRange)
        val bytes = result.stream.readBytes()
        result.stream.close()
        assertEquals("conteudo-do-arquivo", bytes.toString(Charsets.UTF_8))
    }

    @Test fun changePasswordUpdatesTokenFromNewCookie() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        client.setToken("tok-antigo")
        transport.handler = { _, path, _, _ ->
            when (path) {
                "/api/nuvora/change-password" -> jsonResponse(
                    200, """{"ok":true,"user":${userJson()}}""",
                    mapOf("set-cookie" to listOf("nuvora_session=tok-novo; Max-Age=2592000; Path=/api/nuvora")),
                )
                "/api/nuvora/me" -> {
                    // A próxima chamada já usa o token novo.
                    jsonResponse(200, userJson())
                }
                else -> error("unexpected path $path")
            }
        }
        client.changePassword("atual", "nova-forte-123", "nova-forte-123")
        // O transporte guarda os headers da última chamada; refaz o me e confere.
        client.me()
        assertEquals("Bearer tok-novo", transport.lastHeaders["Authorization"])
    }

    @Test fun validatePairingParses() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, path, _, _ ->
            assertEquals("/api/nuvora/pairing/abc123", path)
            jsonResponse(200, """{"ok":true,"serverName":"MXQ 5G","setupDone":true}""")
        }
        val result = client.validatePairing("abc123")
        assertTrue(result.ok)
        assertEquals("MXQ 5G", result.serverName)
        assertTrue(result.setupDone)
    }

    @Test fun storageParsesByUser() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ ->
            jsonResponse(200, """{"totalBytes":240000000000,"freeBytes":100000000000,"usedBytes":5000,
                "byUser":[{"userId":"u1","name":"Zé","email":"ze@exemplo.com","usedBytes":5000,"quotaBytes":0}],
                "hdPresent":true,"hdLabel":"HD 240GB"}""")
        }
        val storage = client.storage()
        assertEquals(240000000000L, storage.totalBytes)
        assertTrue(storage.hdPresent)
        assertEquals("HD 240GB", storage.hdLabel)
        assertEquals(1, storage.byUser.size)
        assertEquals(0L, storage.byUser[0].quotaBytes)
    }

    @Test fun getRemoteAccessParsesStatus() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, path, _, _ ->
            assertEquals("/api/nuvora/remote-access", path)
            jsonResponse(200, """{"tailscaleEnabled":true,"serve":"funnel","hostname":"homedroid","publicUrl":"https://homedroid.taila3598c.ts.net","state":"Running","authUrl":null,"loginRequired":false}""")
        }
        val status = client.getRemoteAccess()
        assertTrue(status.tailscaleEnabled)
        assertEquals("funnel", status.serve)
        assertEquals("https://homedroid.taila3598c.ts.net", status.publicUrl)
        assertEquals("taila3598c.ts.net", status.tailnet)
        assertTrue(status.isPublic)
    }

    @Test fun setRemoteAccessPostsServeAndParsesNewStatus() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { method, path, _, body ->
            assertEquals("POST", method)
            assertEquals("/api/nuvora/remote-access", path)
            assertTrue(body!!.toString(Charsets.UTF_8).contains("\"serve\":\"funnel\""))
            jsonResponse(200, """{"tailscaleEnabled":true,"serve":"funnel","hostname":"homedroid","publicUrl":"https://homedroid.taila3598c.ts.net","state":"Running","authUrl":null,"loginRequired":false}""")
        }
        val status = client.setRemoteAccess("funnel")
        assertEquals("funnel", status.serve)
        assertEquals("https://homedroid.taila3598c.ts.net", status.publicUrl)
    }

    @Test fun setRemoteAccessTailscaleDisabledThrows409() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ ->
            jsonResponse(409, """{"error":"Tailscale is disabled on this server","code":"TAILSCALE_DISABLED"}""")
        }
        val e = assertThrowsNuvora { client.setRemoteAccess("funnel") }
        assertEquals(409, e.status)
        assertEquals("TAILSCALE_DISABLED", e.code)
    }

    @Test fun setRemoteAccessInvalidServeThrows400() {
        val transport = FakeTransport()
        val client = NuvoraClient("http://192.168.1.5:8800", transport)
        transport.handler = { _, _, _, _ ->
            jsonResponse(400, """{"error":"Invalid serve mode","code":"INVALID_SERVE"}""")
        }
        val e = assertThrowsNuvora { client.setRemoteAccess("banana") }
        assertEquals(400, e.status)
        assertEquals("INVALID_SERVE", e.code)
    }

    private fun assertThrowsNuvora(block: () -> Unit): NuvoraApiException {
        try {
            block()
        } catch (e: NuvoraApiException) {
            return e
        }
        fail("expected NuvoraApiException")
        error("unreachable")
    }
}
