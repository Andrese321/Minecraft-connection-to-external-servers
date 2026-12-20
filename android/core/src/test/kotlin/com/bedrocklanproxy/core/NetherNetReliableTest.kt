package com.bedrocklanproxy.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Señalización de las consolas 1.26.70+: mensajes fiables (tipo 3) y acuses (tipo 4). */
class NetherNetReliableTest {
    private fun le(vararg parts: Any): ByteArray = ByteWriterLE().apply {
        for (p in parts) when (p) {
            is Short -> u16(p.toInt())
            is Int -> u32(p)
            is Long -> u64(p)
            is String -> bytes(p.toByteArray())
            is ByteArray -> bytes(p)
        }
    }.toByteArray()

    /** Mensaje incrustado con su prefijo de longitud (que se cuenta a sí mismo). */
    private fun embedded(sender: Long, recipient: Long, text: String, declared: Int = text.toByteArray().size): ByteArray {
        val inner = le(2.toShort(), sender, 1L, recipient, declared, text)
        return le((inner.size + 2).toShort(), inner)
    }

    /** Cuerpo de un paquete tipo 3 (tras la cabecera). */
    private fun reliableBody(recipient: Long, nonce: Long, seq: Long, vararg chunks: ByteArray): ByteArray =
        le(recipient, nonce, seq, *chunks)

    @Test fun parsesLayoutCapturedFromA12670Console() {
        // Mismos bytes que el test de go-nethernet capturado de una consola 1.26.70: emisor 1, destinatario 2.
        val body = reliableBody(2L, 0x1122334455667788L, 5L, embedded(1L, 2L, "Ping"))
        val expected = le(2L, 0x1122334455667788L, 5L, 36.toShort(), 2.toShort(), 1L, 1L, 2L, 4, "Ping")
        assertEquals(expected.toList(), body.toList())
        assertEquals(NetherNet.Reliable(2L, 0x1122334455667788L, 5L, "Ping"), NetherNet.parseReliable(body, senderId = 1L))
    }

    @Test fun joinsLongOfferSplitInSeveralEmbeddedPackets() {
        val body = reliableBody(9L, 7L, 1L, embedded(3L, 9L, "CONNECTREQUEST 42 v=0 "), embedded(3L, 9L, "resto de la oferta"))
        assertEquals("CONNECTREQUEST 42 v=0 resto de la oferta", NetherNet.parseReliable(body, 3L)?.text)
    }

    @Test fun joinsTextThatContinuesAfterTheEmbeddedPacket() {
        val body = reliableBody(9L, 7L, 1L, embedded(3L, 9L, "CONNECTREQUEST 42 parte1"), "+parte2".toByteArray())
        assertEquals("CONNECTREQUEST 42 parte1+parte2", NetherNet.parseReliable(body, 3L)?.text)
    }

    @Test fun lengthFieldMatchesTheGame() {
        fun declared(b: ByteArray) = NetherNet.plaintext(b).let { (it[0].toInt() and 0xFF) or ((it[1].toInt() and 0xFF) shl 8) }
        // Valores de la captura de una consola 1.26.70: el prefijo se cuenta a sí mismo.
        assertEquals(20 + 24, declared(NetherNet.encode(NetherNet.TYPE_ACK, 1L, NetherNet.ackBody(2L, 3L, 4L), version = 1)))
        assertEquals(32 + 4, declared(NetherNet.encode(NetherNet.TYPE_MESSAGE, 1L, NetherNet.messageBody(2L, "Ping"), version = 1)))
        assertEquals(20, declared(NetherNet.encode(NetherNet.TYPE_REQUEST, 1L, ByteArray(0))))
        // Un mensaje largo declara como mucho 1140 bytes de texto.
        assertEquals(32 + 1140, declared(NetherNet.encode(NetherNet.TYPE_MESSAGE, 1L, NetherNet.messageBody(2L, "x".repeat(3000)))))
    }

    @Test fun ackLayout() {
        val pkt = assertNotNull(NetherNet.decode(NetherNet.encode(NetherNet.TYPE_ACK, 10L, NetherNet.ackBody(3L, 7L, 5L), version = 1)))
        assertEquals(NetherNet.TYPE_ACK, pkt.type)
        assertEquals(10L, pkt.senderId)
        assertEquals(le(3L, 7L, 5L).toList(), pkt.body.toList())
    }

    /** WebRTC de mentira: solo anota las ofertas y devuelve una respuesta con huella DTLS. */
    private class FakeRtc : RtcBackend {
        val offers: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun createPeer(listener: RtcPeer.Listener) = object : RtcPeer {
            override fun answer(offerSdp: String, callback: (String?, String?) -> Unit) {
                offers += offerSdp
                callback("v=0\r\ns=-\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=fingerprint:sha-256 AB:CD\r\na=mid:0\r\n", null)
            }
            override fun addRemoteCandidate(candidate: String, mid: String) {}
            override fun send(data: ByteArray) {}
            override fun close() {}
        }
    }

    @Test fun proxyAcknowledgesEveryCopyAndHandlesTheJoinOnce() {
        val rtc = FakeRtc()
        val deadPort = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val p = LanProxy(
            "127.0.0.1", deadPort, listenHost = "127.0.0.1", listenPort = 0, netherNetPort = 0, rtcBackend = rtc,
            netherNetIdentity = NetherNetIdentity.generate(),
        )
        p.start()
        try {
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { console ->
                console.soTimeout = 2000
                val consoleId = 777L
                val offer = "v=0\r\na=fingerprint:sha-256 11:22\r\na=mid:0\r\n"
                val body = reliableBody(p.netherNetId, 0x55L, 1L, embedded(consoleId, p.netherNetId, "CONNECTREQUEST 99 $offer"))
                val pkt = NetherNet.encode(NetherNet.TYPE_RELIABLE, consoleId, body, version = 1)
                val to = InetSocketAddress("127.0.0.1", p.netherNetBoundPort)

                val received = mutableListOf<NetherNet.Packet>()
                repeat(2) { // la consola repite el mensaje: cada copia debe tener su acuse
                    console.send(DatagramPacket(pkt, pkt.size, to))
                    Thread.sleep(300)
                }
                val buf = ByteArray(8192)
                try {
                    while (true) {
                        val dp = DatagramPacket(buf, buf.size)
                        console.soTimeout = 1500
                        console.receive(dp)
                        NetherNet.decode(buf, dp.length)?.let { received += it }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                }

                val acks = received.filter { it.type == NetherNet.TYPE_ACK }
                assertEquals(2, acks.size, "un acuse por cada copia")
                for (a in acks) assertEquals(le(consoleId, 0x55L, 1L).toList(), a.body.toList())
                assertEquals(1, rtc.offers.size, "la repetición no abre una segunda conexión")
                assertTrue(rtc.offers[0].contains("a=fingerprint:sha-256 11:22"))
                val responses = received.filter { it.type == NetherNet.TYPE_MESSAGE }
                    .mapNotNull { NetherNet.parseMessage(it.body) }
                    .filter { it.second.startsWith("CONNECTRESPONSE 99 ") }
                assertEquals(1, responses.size)
                assertEquals(consoleId, responses[0].first)
                assertTrue(responses[0].second.contains("a=identity:"))
            }
        } finally {
            p.stop()
        }
    }
}
