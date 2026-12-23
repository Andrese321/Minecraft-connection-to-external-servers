package com.bedrocklanproxy.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetherNetHttpTest {
    /** Respuesta real de un servidor 1.26.70 que solo habla NetherNet. */
    private val real =
        """{"name":"Hardlands smp","protocol":2259,"version":"1.26.70","level":"HARDLANDS","players":2,"maxPlayers":30,"gameType":0}"""

    private fun server(status: Int, body: String, block: (Int) -> Unit) {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/v1/join") { x ->
            val b = body.toByteArray()
            x.sendResponseHeaders(status, if (b.isEmpty()) -1 else b.size.toLong())
            x.responseBody.use { it.write(b) }
        }
        s.start()
        try { block(s.address.port) } finally { s.stop(0) }
    }

    @Test fun readsPlainHttpServer() = server(200, real) { port ->
        val st = assertNotNull(NetherNetHttp.query("127.0.0.1", port, 2000))
        assertFalse(st.https, "este servidor no tiene HTTPS")
        assertEquals("Hardlands smp", st.name)
        assertEquals(2259, st.protocol)
        assertEquals("1.26.70", st.version)
        assertEquals("HARDLANDS", st.level)
        assertEquals(2 to 30, st.players to st.maxPlayers)
        assertFalse(st.creative)
    }

    @Test fun emptyBodyStillMeansNetherNet() = server(200, "") { port ->
        assertNull(assertNotNull(NetherNetHttp.query("127.0.0.1", port, 2000)).name)
    }

    @Test fun otherWebServersAreNotNetherNet() {
        server(404, "{}") { assertNull(NetherNetHttp.query("127.0.0.1", it, 2000)) }
        server(200, "<html></html>") { assertNull(NetherNetHttp.query("127.0.0.1", it, 2000)) }
    }

    @Test fun decodesEscapes() {
        val st = assertNotNull(NetherNetHttp.parse("""{"name":"Se\u00f1or \"X\" \/ Y","gameType":1}""", true, 0))
        assertEquals("Señor \"X\" / Y", st.name)
        assertTrue(st.https && st.creative)
    }
}
