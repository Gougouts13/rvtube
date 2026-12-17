package com.tubelibre.app

import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Petit serveur HTTP sur le téléphone : le Chromecast y lit la vidéo, que le téléphone va chercher
 * chez YouTube (par le VPN s'il est actif, par morceaux de 4 Mo pour éviter le bridage).
 * Les liens YouTube sont liés à l'adresse internet du téléphone : le Chromecast ne pourrait pas
 * toujours les lire directement.
 */
object Relay {
    class Src(val url: String, val length: Long, val mime: String)

    private val srcs = ConcurrentHashMap<String, Src>()
    @Volatile private var server: ServerSocket? = null
    @Volatile var manifest: String = ""
    private const val CHUNK = 4L * 1024 * 1024

    @Synchronized
    fun start(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0)
        server = s
        thread(isDaemon = true, name = "rvtube-relay") {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: IOException) { break }
                thread(isDaemon = true) { serve(c) }
            }
        }
        return s.localPort
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: IOException) {}
        server = null
        srcs.clear()
        manifest = ""
    }

    fun clear() { srcs.clear(); manifest = "" }

    fun put(key: String, src: Src) { srcs[key] = src }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8192) throw IOException("ligne trop longue")
            sb.append(c.toChar())
        }
    }

    private fun serve(sock: Socket) = sock.use { s ->
        try {
            s.soTimeout = 60_000
            val inp = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            val parts = (readLine(inp) ?: return@use).split(' ')
            if (parts.size < 2) return@use
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            while (true) {
                val h = readLine(inp) ?: return@use
                if (h.isEmpty()) break
                headers[h.substringBefore(':').trim().lowercase()] = h.substringAfter(':', "").trim()
            }
            when {
                method == "OPTIONS" -> head(out, "204 No Content", mapOf("Content-Length" to "0"))
                path == "/manifest.mpd" -> {
                    val b = manifest.toByteArray()
                    head(out, "200 OK", mapOf("Content-Type" to "application/dash+xml", "Content-Length" to "${b.size}"))
                    if (method != "HEAD") out.write(b)
                }
                path.startsWith("/s/") -> stream(out, method, srcs[path.removePrefix("/s/")], headers["range"])
                else -> head(out, "404 Not Found", mapOf("Content-Length" to "0"))
            }
            out.flush()
        } catch (_: IOException) {
            // le Chromecast a fermé la connexion (avance rapide, arrêt…) : normal
        }
    }

    private fun head(out: OutputStream, status: String, h: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 $status\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        sb.append("Access-Control-Allow-Headers: Range, Content-Type, Origin, Accept\r\n")
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
        for ((k, v) in h) sb.append("$k: $v\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
    }

    private fun stream(out: OutputStream, method: String, src: Src?, range: String?) {
        if (src == null) { head(out, "404 Not Found", mapOf("Content-Length" to "0")); return }
        val total = src.length
        var start = 0L
        var end = total - 1
        val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").find(it) }
        if (m != null) {
            val a = m.groupValues[1]; val b = m.groupValues[2]
            if (a.isEmpty()) {
                start = maxOf(0L, total - (b.toLongOrNull() ?: 0L))
            } else {
                start = a.toLong()
                if (b.isNotEmpty()) end = minOf(b.toLong(), total - 1)
            }
        }
        if (start >= total || start > end) {
            head(out, "416 Range Not Satisfiable", mapOf("Content-Range" to "bytes */$total", "Content-Length" to "0"))
            return
        }
        val h = linkedMapOf("Content-Type" to src.mime, "Content-Length" to "${end - start + 1}", "Accept-Ranges" to "bytes")
        if (m != null) h["Content-Range"] = "bytes $start-$end/$total"
        head(out, if (m != null) "206 Partial Content" else "200 OK", h)
        if (method == "HEAD") return
        var pos = start
        val buf = ByteArray(64 * 1024)
        while (pos <= end) {
            val to = minOf(end, pos + CHUNK - 1)
            val req = Request.Builder().url(src.url)
                .header("Range", "bytes=$pos-$to")
                .header("User-Agent", OkDownloader.userAgentFor(src.url)).build()
            val before = pos
            OkDownloader.client.newCall(req).execute().use { r ->
                if (r.code != 206) throw IOException("YouTube : HTTP ${r.code}")
                val body = r.body!!.byteStream()
                while (pos <= to) {
                    val n = body.read(buf, 0, minOf(buf.size.toLong(), to - pos + 1).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    pos += n
                }
            }
            if (pos == before) throw IOException("YouTube : réponse vide")
        }
    }

    /** Taille d'un flux YouTube (paramètre clen du lien, sinon demandée au serveur). */
    fun lengthOf(url: String, known: Long = -1): Long {
        if (known > 0) return known
        android.net.Uri.parse(url).getQueryParameter("clen")?.toLongOrNull()?.let { return it }
        val req = Request.Builder().url(url).header("Range", "bytes=0-0")
            .header("User-Agent", OkDownloader.userAgentFor(url)).build()
        OkDownloader.client.newCall(req).execute().use { r ->
            return r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                ?: throw IOException("Taille du flux inconnue (HTTP ${r.code})")
        }
    }
}
