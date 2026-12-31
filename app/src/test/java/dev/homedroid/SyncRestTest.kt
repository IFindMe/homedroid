package dev.homedroid

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

/**
 * The REST client against a real loopback HTTP server (JDK built-in): paths, the API key
 * header, bodies and the null/false-on-failure contract the coordinator relies on.
 */
class SyncRestTest {
    private var server: HttpServer? = null
    private var port = 0
    private val seen = mutableListOf<String>()
    private val headers = mutableListOf<String>()
    private val bodies = mutableListOf<String>()

    @After fun stop() {
        server?.stop(0)
        server = null
    }

    private fun start(handler: (String, String, String?) -> Pair<Int, String>): SyncRest {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = null
        s.createContext("/") { ex ->
            val path = ex.requestURI.path + (ex.requestURI.query?.let { "?$it" } ?: "")
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
            seen.add("${ex.requestMethod} $path")
            headers.add(ex.requestHeaders.getFirst("X-API-Key").orEmpty())
            bodies.add(body.orEmpty())
            val (code, text) = handler(ex.requestMethod, path, body)
            val bytes = text.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        s.start()
        port = s.address.port
        server = s
        return SyncRest("TESTKEY", port)
    }

    @Test fun getSendsTheApiKeyAndParsesObjects() {
        val rest = start { _, _, _ -> 200 to """{"myID":"ABC-123","uptime":42}""" }
        val st = rest.status()
        assertNotNull(st)
        assertEquals("ABC-123", st!!.getString("myID"))
        assertEquals("ABC-123", rest.myId())
        assertEquals("GET /rest/system/status", seen[0])
        assertEquals("TESTKEY", headers[0])
    }

    @Test fun getArrayParsesBareArrays() {
        val rest = start { _, path, _ ->
            if (path.startsWith("/rest/config/folders")) 200 to """[{"id":"homedroid-x"},{"id":"other"}]"""
            else 200 to """{"myID":"ABC"}"""
        }
        val arr: JSONArray? = rest.getArray("/rest/config/folders")
        assertEquals(2, arr?.length())
        assertEquals("homedroid-x", arr?.getJSONObject(0)?.getString("id"))
        // An object body is not an array, and vice versa.
        assertNull(rest.getArray("/rest/system/status"))
        assertNull(rest.get("/rest/config/folders"))
    }

    @Test fun putSendsTheBodyAndReportsSuccess() {
        val rest = start { _, _, _ -> 200 to "" }
        assertTrue(rest.put("/rest/config/folders/homedroid-x", JSONObject().put("a", 1)))
        assertEquals("PUT /rest/config/folders/homedroid-x", seen[0])
        assertEquals(1, JSONObject(bodies[0]).getInt("a"))
    }

    @Test fun deleteAcceptsNoContent() {
        val rest = start { _, _, _ -> 204 to "" }
        assertTrue(rest.delete("/rest/config/folders/homedroid-x"))
        assertEquals("DELETE /rest/config/folders/homedroid-x", seen[0])
    }

    @Test fun errorsAreNullsNotExceptions() {
        val rest = start { _, _, _ -> 500 to "boom" }
        assertNull(rest.status())
        assertNull(rest.getArray("/rest/config/folders"))
        assertFalse(rest.put("/x", JSONObject()))
        assertFalse(rest.delete("/x"))
    }

    @Test fun aDeadEngineIsNullsNotExceptions() {
        // Nothing listening on this port: every call must answer null/false, never throw.
        val rest = SyncRest("TESTKEY", port = 1) // port 1 is reserved and nothing serves it
        assertNull(rest.status())
        assertNull(rest.myId())
        assertNull(rest.version())
        assertFalse(rest.put("/rest/config/folders/x", JSONObject()))
        assertFalse(rest.delete("/rest/config/folders/x"))
        assertNull(rest.completion("homedroid-x", "DEV"))
        assertNull(rest.folderStatus("homedroid-x"))
    }

    @Test fun completionAndFolderStatusUseTheDocumentedQueryShapes() {
        val rest = start { _, path, _ ->
            when {
                path.startsWith("/rest/db/completion") -> 200 to """{"completion":87,"globalBytes":100}"""
                path.startsWith("/rest/db/status") -> 200 to """{"state":"idle","needBytes":0}"""
                else -> 404 to ""
            }
        }
        assertEquals(87, rest.completion("homedroid-vaultwarden", "DEVABC"))
        assertEquals("idle", rest.folderStatus("homedroid-vaultwarden")?.getString("state"))
        assertTrue(seen[0].startsWith("GET /rest/db/completion?folder=homedroid-vaultwarden&device=DEVABC"))
        assertTrue(seen[1].startsWith("GET /rest/db/status?folder=homedroid-vaultwarden"))
    }
}