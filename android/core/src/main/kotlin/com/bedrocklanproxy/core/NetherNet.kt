package com.bedrocklanproxy.core

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Descubrimiento LAN de NetherNet (Minecraft Bedrock 26.60 y posteriores).
 *
 * Desde la 26.60 las consolas ya no buscan partidas LAN con RakNet (UDP 19132):
 * envían por difusión un "DiscoveryRequest" al puerto UDP 7551 y esperan un
 * "DiscoveryResponse" con los datos del servidor.
 *
 * Cada datagrama es: HMAC-SHA256(texto) [32 bytes] + AES-256-ECB/PKCS7(texto).
 * La clave de ambos es SHA-256 del entero de 64 bits 0xDEADBEEF en little endian.
 * Texto (little endian): u16 longitud del resto, u16 tipo, u64 id del emisor,
 * 8 bytes a cero y el cuerpo del paquete.
 */
object NetherNet {
    const val DISCOVERY_PORT = 7551

    const val TYPE_REQUEST = 0
    const val TYPE_RESPONSE = 1
    const val TYPE_MESSAGE = 2
    /** Desde 1.26.70: un mensaje de señalización con destinatario, nonce y secuencia, que se repite hasta recibir acuse. */
    const val TYPE_RELIABLE = 3
    /** Desde 1.26.70: acuse de recibo de un TYPE_RELIABLE. */
    const val TYPE_ACK = 4

    /** Longitud + tipo + emisor + versión + destinatario + longitud del texto. */
    private const val MESSAGE_HEADER_LENGTH = 32
    private const val MAX_DECLARED_MESSAGE_DATA = 1140

    private val key: ByteArray = MessageDigest.getInstance("SHA-256").digest(
        ByteArray(8).also { b -> val v = 0xDEADBEEFL; for (i in 0 until 8) b[i] = (v shr (8 * i)).toByte() },
    )

    data class Packet(val type: Int, val senderId: Long, val body: ByteArray)

    private fun cipher(mode: Int): Cipher =
        Cipher.getInstance("AES/ECB/PKCS5Padding").apply { init(mode, SecretKeySpec(key, "AES")) }

    private fun hmac(data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    /**
     * @param version campo de 8 bytes tras el id del emisor: antes relleno a cero, desde 1.26.70 la
     *   versión del descubrimiento (1). Los acuses se envían con 1, como hace el juego.
     */
    fun encode(type: Int, senderId: Long, body: ByteArray, version: Long = 0): ByteArray {
        val inner = ByteWriterLE()
        inner.u16(type)
        inner.u64(senderId)
        inner.u64(version)
        inner.bytes(body)
        val innerBytes = inner.toByteArray()
        // Como el juego: la longitud cuenta todo el contenido, incluido este prefijo de 2 bytes. En los
        // mensajes de señalización se declara como mucho 1140 bytes de texto (el resto se lee igual).
        val declared = if (type == TYPE_MESSAGE && body.size >= 12) {
            MESSAGE_HEADER_LENGTH + minOf(body.size - 12, MAX_DECLARED_MESSAGE_DATA)
        } else {
            innerBytes.size + 2
        }
        val plain = ByteWriterLE().apply { u16(minOf(declared, 0xFFFF)); bytes(innerBytes) }.toByteArray()
        return hmac(plain) + cipher(Cipher.ENCRYPT_MODE).doFinal(plain)
    }

    /** Texto descifrado de un datagrama (para pruebas). */
    internal fun plaintext(data: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE).doFinal(data, 32, data.size - 32)

    /** Descifra y verifica un datagrama. Devuelve null si no es válido. */
    fun decode(data: ByteArray, length: Int = data.size): Packet? {
        if (length < 32 + 16 || (length - 32) % 16 != 0) return null
        val plain = try {
            cipher(Cipher.DECRYPT_MODE).doFinal(data, 32, length - 32)
        } catch (_: Exception) {
            return null
        }
        if (!MessageDigest.isEqual(hmac(plain), data.copyOfRange(0, 32))) return null
        if (plain.size < 20) return null
        val type = (plain[2].toInt() and 0xFF) or ((plain[3].toInt() and 0xFF) shl 8)
        var sender = 0L
        for (i in 0 until 8) sender = sender or ((plain[4 + i].toLong() and 0xFF) shl (8 * i))
        return Packet(type, sender, plain.copyOfRange(20, plain.size))
    }

    /** Cuerpo de un DiscoveryResponse: u32 longitud + datos del servidor en hexadecimal (ASCII). */
    fun responseBody(advertisement: ByteArray): ByteArray {
        val hex = advertisement.joinToString("") { "%02x".format(it) }.toByteArray(Charsets.US_ASCII)
        return ByteWriterLE().apply { u32(hex.size); bytes(hex) }.toByteArray()
    }

    /** Cuerpo de un DiscoveryMessage: u64 destinatario + u32 longitud + texto de señalización. */
    fun messageBody(recipientId: Long, text: String): ByteArray {
        val b = text.toByteArray(Charsets.UTF_8)
        return ByteWriterLE().apply { u64(recipientId); u32(b.size); bytes(b) }.toByteArray()
    }

    /** Mensaje fiable (tipo 3) de una consola 1.26.70+. */
    data class Reliable(val recipientId: Long, val nonce: Long, val sequence: Long, val text: String)

    /**
     * Lee un paquete tipo 3: u64 destinatario, u64 nonce, u64 secuencia y luego el mensaje de
     * señalización incrustado (u16 longitud incluyéndose a sí misma, u16 tipo 2, u64 emisor,
     * u64 versión, u64 destinatario, u32 longitud del texto y el texto). Un texto largo (la oferta
     * SDP) no cabe: sigue detrás, como más mensajes incrustados o como texto suelto, y se une.
     */
    fun parseReliable(body: ByteArray, senderId: Long): Reliable? {
        if (body.size < 26) return null
        val recipient = le64(body, 0)
        val nonce = le64(body, 8)
        val sequence = le64(body, 16)
        val embeddedLength = le16(body, 24)
        val fits = embeddedLength >= 2 && 26 + embeddedLength - 2 <= body.size
        val embedded = if (fits) body.copyOfRange(26, 26 + embeddedLength - 2) else body.copyOfRange(24, body.size)
        val first = parseEmbedded(embedded, senderId, recipient) ?: return null
        val text = StringBuilder(first)
        if (fits) {
            val tail = body.copyOfRange(26 + embeddedLength - 2, body.size)
            var pos = 0
            while (pos < tail.size) {
                if (tail.size - pos >= 2) {
                    val len = le16(tail, pos)
                    if (len >= 2 && len <= tail.size - pos) {
                        val more = parseEmbedded(tail.copyOfRange(pos + 2, pos + len), senderId, recipient)
                        if (more != null) { text.append(more); pos += len; continue }
                    }
                }
                text.append(String(tail, pos, tail.size - pos, Charsets.UTF_8).trimEnd('\u0000'))
                pos = tail.size
            }
        }
        return Reliable(recipient, nonce, sequence, text.toString())
    }

    /** Mensaje incrustado: u16 tipo 2, u64 emisor, u64 versión, u64 destinatario, u32 longitud, texto. */
    private fun parseEmbedded(b: ByteArray, senderId: Long, recipient: Long): String? {
        if (b.size < 30 || le16(b, 0) != TYPE_MESSAGE || le64(b, 2) != senderId || le64(b, 18) != recipient) return null
        val declared = le32(b, 26)
        val available = b.size - 30
        val n = if (declared in 0..available) declared else available
        return String(b, 30, n, Charsets.UTF_8)
    }

    /** Cuerpo del acuse (tipo 4): emisor del mensaje fiable, su nonce y su secuencia. */
    fun ackBody(reliableSenderId: Long, nonce: Long, sequence: Long): ByteArray =
        ByteWriterLE().apply { u64(reliableSenderId); u64(nonce); u64(sequence) }.toByteArray()

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, o: Int): Int { var v = 0; for (i in 0 until 4) v = v or ((b[o + i].toInt() and 0xFF) shl (8 * i)); return v }
    private fun le64(b: ByteArray, o: Int): Long { var v = 0L; for (i in 0 until 8) v = v or ((b[o + i].toLong() and 0xFF) shl (8 * i)); return v }

    /** Lee un DiscoveryMessage: (destinatario, texto). */
    fun parseMessage(body: ByteArray): Pair<Long, String>? {
        if (body.size < 12) return null
        var recipient = 0L
        for (i in 0 until 8) recipient = recipient or ((body[i].toLong() and 0xFF) shl (8 * i))
        // La longitud declarada no es fiable en algunas consolas: se usa el resto del paquete.
        return recipient to String(body, 12, body.size - 12, Charsets.UTF_8)
    }

    /**
     * Datos del servidor que muestra la consola en la lista LAN (formato versión 7):
     * nombre, protocolo, versión, mundo, jugadores, máximo, modo de juego, flags,
     * nonce y tipo de conexión (4 = LAN).
     */
    fun advertisement(
        name: String,
        protocol: Int,
        gameVersion: String,
        levelName: String,
        players: Int,
        maxPlayers: Int,
        gamemode: Int,
        nonce: String,
    ): ByteArray {
        val w = ByteWriterLE()
        w.u8(7)
        w.string(name)
        w.zigzag32(protocol)
        w.string(gameVersion)
        w.string(levelName)
        w.zigzag32(players)
        w.zigzag32(maxPlayers)
        w.zigzag32(gamemode)
        w.u8(0) // mundo del editor
        w.u8(0) // extremo
        w.u8(1) // acepta cuentas con sesión de Xbox
        w.u8(1) // acepta cuentas autofirmadas
        w.string(nonce)
        w.zigzag32(4) // tipo de conexión: LAN
        return w.toByteArray()
    }
}

internal class ByteWriterLE {
    private val out = java.io.ByteArrayOutputStream()
    fun u8(v: Int) = out.write(v and 0xFF)
    fun bytes(b: ByteArray) = out.write(b)
    fun u16(v: Int) { u8(v); u8(v shr 8) }
    fun u32(v: Int) { for (i in 0 until 4) u8(v shr (8 * i)) }
    fun u64(v: Long) { for (i in 0 until 8) u8((v shr (8 * i)).toInt()) }
    fun varUInt(value: Int) {
        var v = value
        while (v and 0x7F.inv() != 0) { u8((v and 0x7F) or 0x80); v = v ushr 7 }
        u8(v)
    }
    fun zigzag32(v: Int) = varUInt((v shl 1) xor (v shr 31))
    fun string(s: String) { val b = s.toByteArray(Charsets.UTF_8); varUInt(b.size); bytes(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}
