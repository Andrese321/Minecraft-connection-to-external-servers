package com.bedrocklanproxy.core

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Lo que contesta un servidor NetherNet en `GET /v1/join`. */
data class JoinStatus(
    /** Contestó por HTTPS con un certificado de confianza (lo que exigen las consolas 26.70+). */
    val https: Boolean,
    val name: String?,
    val protocol: Int?,
    val version: String?,
    val level: String?,
    val players: Int?,
    val maxPlayers: Int?,
    val creative: Boolean,
    val latencyMs: Long,
)

/** Dirección del puente HTTPS (carpeta `puente/`), tal como la escribe el usuario. */
data class BridgeAddress(val host: String, val port: Int = 443) {
    override fun toString() = if (port == 443) host else "$host:$port"

    companion object {
        /** Acepta `https://nombre.workers.dev/`, `nombre.workers.dev` o `nombre:8443`. Vacío = sin puente. */
        fun parse(text: String): BridgeAddress? {
            val clean = text.trim().substringAfter("://").substringBefore('/').trim()
            if (clean.isEmpty()) return null
            val host = clean.substringBefore(':').lowercase()
            val port = if (':' in clean) clean.substringAfter(':').toIntOrNull() ?: -1 else 443
            // Hace falta un nombre: los certificados de confianza no se dan para una IP cualquiera.
            require(port in 1..65535 && Regex("[a-z0-9-]+(\\.[a-z0-9-]+)+").matches(host) && host.any { it.isLetter() }) {
                "la dirección del puente no es válida (ejemplo: puente.usuario.workers.dev)"
            }
            return BridgeAddress(host, port)
        }
    }
}

/**
 * Señalización NetherNet por HTTP(S): desde la 26.60 Minecraft entra a un servidor por su IP
 * preguntando primero `GET /v1/join` en el puerto (TCP) del servidor. Los servidores que solo hablan
 * NetherNet no contestan al ping de RakNet, así que esta es la forma de saber si están encendidos.
 */
object NetherNetHttp {
    const val PATH = "/v1/join"
    private const val MAX_BODY = 64 * 1024

    /**
     * Pregunta por HTTPS y, si no contesta bien, por HTTP.
     * @return lo que dijo el servidor, o null si no habla NetherNet en ese puerto.
     */
    fun query(host: String, port: Int, timeoutMs: Int = 5000): JoinStatus? =
        get("https", host, port, timeoutMs) ?: get("http", host, port, timeoutMs)

    /** Solo por HTTPS con certificado de confianza, como lo ve una consola 26.70+. */
    fun queryHttps(host: String, port: Int, timeoutMs: Int = 5000): JoinStatus? = get("https", host, port, timeoutMs)

    private fun get(scheme: String, host: String, port: Int, timeoutMs: Int): JoinStatus? {
        var connection: HttpURLConnection? = null
        return try {
            val started = System.nanoTime()
            val c = URL(scheme, host, port, PATH).openConnection() as HttpURLConnection
            connection = c
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("User-Agent", "libhttpclient/1.0.0.0")
            if (c.responseCode !in 200..299) return null
            val body = c.inputStream.use(::readLimited)
            parse(body, scheme == "https", (System.nanoTime() - started) / 1_000_000)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun readLimited(input: InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < MAX_BODY) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    /** El cuerpo es un objeto JSON plano; puede venir vacío (vale igual como «hablo NetherNet»). */
    internal fun parse(body: String, https: Boolean, latencyMs: Long): JoinStatus? {
        val text = body.trim()
        // Una página web cualquiera también contesta 200: solo vale JSON o nada.
        if (text.isNotEmpty() && !text.startsWith("{")) return null
        return JoinStatus(
            https = https,
            name = string(text, "name"),
            protocol = int(text, "protocol"),
            version = string(text, "version"),
            level = string(text, "level"),
            players = int(text, "players"),
            maxPlayers = int(text, "maxPlayers"),
            creative = int(text, "gameType") == 1,
            latencyMs = latencyMs,
        )
    }

    private fun int(json: String, key: String): Int? =
        Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)?.toIntOrNull()

    private fun string(json: String, key: String): String? {
        val raw = Regex("\"$key\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)?.groupValues?.get(1) ?: return null
        return Regex("\\\\(u[0-9a-fA-F]{4}|.)").replace(raw) { m ->
            val e = m.groupValues[1]
            when {
                e.length == 5 -> e.substring(1).toInt(16).toChar().toString()
                e == "n" || e == "r" || e == "t" -> " "
                e == "b" || e == "f" -> ""
                else -> e
            }
        }.ifBlank { null }
    }
}
