package com.bedrocklanproxy.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Consolas 26.70+: a dónde se manda a la consola según tenga HTTPS el servidor y haya puente. */
class BridgeTest {
    private val bridge = BridgeAddress("puente.usuario.workers.dev")

    /** Recorre la entrada completa de una consola con un WebRTC simulado y devuelve el destino del Transfer. */
    private fun transferTarget(protocol: Int, bridge: BridgeAddress?, https: Boolean?): Pair<String, Int> {
        lateinit var rtc: RtcPeer.Listener
        val sent = ArrayList<ByteArray>()
        val backend = object : RtcBackend {
            override fun createPeer(listener: RtcPeer.Listener) = object : RtcPeer {
                init { rtc = listener }
                override fun answer(offerSdp: String, callback: (String?, String?) -> Unit) {}
                override fun addRemoteCandidate(candidate: String, mid: String) {}
                override fun send(data: ByteArray) { sent += data }
                override fun close() {}
            }
        }
        val s = NetherNetSession(
            "1", backend, NetherNetIdentity.generate(), "172.96.172.240", 25776, "Mundo",
            bridge = bridge, targetHasHttps = { https }, signal = {}, log = { _, _ -> },
        )
        s.onConnectRequest("v=0\r\n")
        rtc.onReliableOpen()
        fun packet(id: Int, body: GameWriter.() -> Unit = {}) = GameWriter().apply { varUInt(id); body() }.toByteArray()
        fun receive(vararg packets: ByteArray, compressed: Boolean = true) {
            val batch = BedrockPackets.batch(packets.toList())
            rtc.onReliableMessage(byteArrayOf(0) + (if (compressed) byteArrayOf(-1) else byteArrayOf()) + batch)
        }
        receive(packet(BedrockPackets.ID_REQUEST_NETWORK_SETTINGS) { i32be(protocol) }, compressed = false)
        receive(packet(BedrockPackets.ID_LOGIN) { i32be(protocol) })
        repeat(2) { receive(packet(BedrockPackets.ID_RESOURCE_PACK_CLIENT_RESPONSE)) }
        receive(packet(BedrockPackets.ID_REQUEST_CHUNK_RADIUS) { varInt(8) })
        receive(packet(BedrockPackets.ID_SET_LOCAL_PLAYER_AS_INITIALIZED))
        receive(packet(BedrockPackets.ID_PLAYER_AUTH_INPUT))
        assertTrue(s.transferSent)
        val last = BedrockPackets.splitBatch(BedrockPackets.inflate(sent.last(), 2)).single()
        assertEquals(BedrockPackets.ID_TRANSFER, BedrockPackets.packetId(last))
        // Transfer: id, texto (longitud + bytes) y puerto en little endian.
        val length = last[1].toInt()
        val port = (last[2 + length].toInt() and 0xFF) or ((last[3 + length].toInt() and 0xFF) shl 8)
        assertEquals(0, last[4 + length].toInt(), "no se pide recargar el mundo")
        return String(last, 2, length) to port
    }

    @Test fun newConsolesGoThroughTheBridgeWhenTheServerHasNoHttps() {
        assertEquals("puente.usuario.workers.dev" to 443, transferTarget(2259, bridge, false))
        assertEquals("puente.usuario.workers.dev" to 443, transferTarget(2259, bridge, null))
    }

    @Test fun bridgeIsNotUsedWhenItIsNotNeeded() {
        val direct = "172.96.172.240" to 25776
        assertEquals(direct, transferTarget(2259, bridge, true)) // el servidor ya tiene HTTPS
        assertEquals(direct, transferTarget(2225, bridge, false)) // consola 26.60: acepta HTTP
        assertEquals(direct, transferTarget(2259, null, false)) // sin puente configurado
    }

    @Test fun parsesWhatTheUserPastes() {
        assertNull(BridgeAddress.parse("  "))
        assertEquals(bridge, BridgeAddress.parse(" https://Puente.usuario.workers.dev/ "))
        assertEquals(BridgeAddress("a.ejemplo.com", 8443), BridgeAddress.parse("a.ejemplo.com:8443"))
        for (bad in listOf("172.96.172.240", "hola", "a.com:x", "a b.com")) {
            assertFailsWith<IllegalArgumentException>(bad) { BridgeAddress.parse(bad) }
        }
    }

    /** Un servidor que solo habla NetherNet (sin ping de RakNet) se detecta por HTTP y se anuncia con su nombre. */
    @Test fun httpOnlyServerIsShownOnline() {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v1/join") { x ->
            val b = """{"name":"Hardlands smp","protocol":2259,"version":"1.26.70","level":"HARDLANDS","players":2,"maxPlayers":30,"gameType":0}""".toByteArray()
            x.sendResponseHeaders(200, b.size.toLong()); x.responseBody.use { it.write(b) }
        }
        http.start()
        val messages = java.util.Collections.synchronizedList(ArrayList<String>())
        val p = LanProxy(
            "127.0.0.1", http.address.port, listenHost = "127.0.0.1", listenPort = 0, netherNetPort = 0,
            listener = { _, m -> messages += m }, pingIntervalMs = 100, fallbackAfterMs = 200,
        )
        try {
            p.start()
            assertTrue(p.waitOnline(3000), "no se detectó el servidor por HTTP")
            Thread.sleep(500) // no debe volver a «sin respuesta» aunque no conteste al ping
            assertTrue(p.online && !p.blind)
            assertEquals("Hardlands smp", p.serverInfo?.name)
            assertEquals("2" to "30", p.serverInfo?.players to p.serverInfo?.maxPlayers)
            assertTrue(messages.any { "no tiene HTTPS" in it }, messages.toString())
        } finally {
            p.stop()
            http.stop(0)
        }
    }
}
