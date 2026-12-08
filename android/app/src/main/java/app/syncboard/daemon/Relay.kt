package app.syncboard.daemon

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The online relay, relay.copylee.cn (protocol §13). When the PC isn't on this LAN, the phone
 * reaches it through the relay: an HTTPS request upgraded to a raw byte stream, on which the
 * usual end-to-end encrypted session (§3) runs. Both ends sign in to the same copylee.cn
 * account; the relay only forwards ciphertext.
 */
object Relay {
    const val HOST = "relay.copylee.cn"
    /** Shown as a PC's address while its session runs through the relay. */
    const val SHOWN = "中继"

    /** The relay answered without upgrading: [status] and its message. */
    class Refused(val status: Int, val detail: String) : IOException(detail)

    private fun tls(): SSLSocket {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(HOST, 443), 8000)
            raw.tcpNoDelay = true
            raw.soTimeout = 25_000
            val s = SSLSocketFactory.getDefault().let { it as SSLSocketFactory }.createSocket(raw, HOST, 443, true) as SSLSocket
            s.startHandshake()
            // createSocket(raw, host...) checks the certificate chain, not the name: do that here.
            val ok = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(HOST, s.session)
            if (!ok) {
                s.close()
                throw IOException("中继证书与域名不符")
            }
            return s
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private fun head(method: String, path: String, token: String?, extra: String, len: Int): ByteArray {
        val auth = if (token != null) "Authorization: Bearer $token\r\n" else ""
        return ("$method $path HTTP/1.1\r\nHost: $HOST\r\nUser-Agent: SyncBoard-Android\r\n$auth$extra" +
            "Content-Length: $len\r\n\r\n").toByteArray()
    }

    /** Status line and headers, read byte by byte so nothing after them is consumed. */
    private fun readHead(input: InputStream): Pair<Int, Map<String, String>> {
        val buf = ByteArrayOutputStream()
        var last = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("中继连接中断")
            buf.write(b)
            last = (last shl 8) or b
            if (last == 0x0d0a0d0a) break
            if (buf.size() > 16 * 1024) throw IOException("中继应答过长")
        }
        val lines = buf.toString("ISO-8859-1").split("\r\n")
        val status = lines.first().split(" ").getOrNull(1)?.toIntOrNull() ?: throw IOException("中继应答无效")
        val headers = lines.drop(1).mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()
        return status to headers
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): JSONObject {
        val bytes = if (headers["transfer-encoding"].equals("chunked", ignoreCase = true)) {
            val out = ByteArrayOutputStream()
            while (true) {
                val line = StringBuilder()
                while (!line.endsWith("\r\n")) { val b = input.read(); if (b < 0) throw IOException("中继连接中断"); line.append(b.toChar()) }
                val size = line.trim().split(';').first().toInt(16)
                val chunk = ByteArray(size + 2)
                java.io.DataInputStream(input).readFully(chunk)
                if (size == 0) break
                out.write(chunk, 0, size)
                if (out.size() > 1 shl 20) throw IOException("中继应答过长")
            }
            out.toByteArray()
        } else {
            val n = headers["content-length"]?.toIntOrNull()
            if (n != null) ByteArray(n.coerceAtMost(1 shl 20)).also { java.io.DataInputStream(input).readFully(it) }
            else input.readBytes()
        }
        return runCatching { JSONObject(String(bytes)) }.getOrDefault(JSONObject())
    }

    /** A JSON request (login, logout). Returns the status and body. */
    fun request(method: String, path: String, token: String?, body: JSONObject?): Pair<Int, JSONObject> {
        tls().use { s ->
            val data = body?.toString()?.toByteArray() ?: ByteArray(0)
            val out = s.outputStream
            out.write(head(method, path, token, "Content-Type: application/json\r\nConnection: close\r\n", data.size))
            out.write(data)
            out.flush()
            val input = s.inputStream
            val (status, headers) = readHead(input)
            return status to readBody(input, headers)
        }
    }

    /** An upgraded byte stream ([Refused] when the relay says no). */
    fun open(path: String, token: String): Socket {
        val s = tls()
        try {
            s.outputStream.write(head("GET", path, token, "Connection: Upgrade\r\nUpgrade: syncboard-relay\r\n", 0))
            s.outputStream.flush()
            val (status, headers) = readHead(s.inputStream)
            if (status != 101) {
                val body = runCatching { readBody(s.inputStream, headers) }.getOrDefault(JSONObject())
                throw Refused(status, body.optString("detail").ifEmpty { "中继返回 $status" })
            }
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }
}
