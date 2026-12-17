package com.tubelibre.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** Un Chromecast (ou télé / enceinte compatible Google Cast) trouvé sur le Wi-Fi. */
class CastDevice(val id: String, val name: String, val host: String, val port: Int, val model: String, val video: Boolean)

/** Recherche des appareils Google Cast sur le réseau local (mDNS « _googlecast._tcp »). */
class CastDiscovery(ctx: Context, private val onUpdate: (List<CastDevice>) -> Unit) {
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, CastDevice>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var running = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onServiceFound(info: NsdServiceInfo) = main.post { queue.addLast(info); next() }.let { }
        override fun onServiceLost(info: NsdServiceInfo) =
            main.post { if (found.remove(info.serviceName) != null) publish() }.let { }
    }

    fun start() {
        if (running) return
        running = true
        nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    }

    fun stop() {
        if (!running) return
        running = false
        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun next() {
        if (resolving || !running) return
        val info = queue.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) =
                main.post { resolving = false; next() }.let { }
            override fun onServiceResolved(si: NsdServiceInfo) = main.post {
                resolving = false
                add(si)
                next()
            }.let { }
        })
    }

    @Suppress("DEPRECATION")
    private fun add(si: NsdServiceInfo) {
        val host = si.host?.hostAddress ?: return
        val attrs = si.attributes
        fun attr(k: String) = attrs[k]?.let { String(it) }
        val ca = attr("ca")?.toIntOrNull() ?: 5
        found[si.serviceName] = CastDevice(
            id = attr("id") ?: si.serviceName,
            name = attr("fn") ?: si.serviceName,
            host = host, port = si.port,
            model = attr("md") ?: "",
            video = (ca and 1) != 0,
        )
        publish()
    }

    private fun publish() = onUpdate(found.values.toList())
}

/** Connexion « Cast V2 » : TLS sur le port 8009, messages protobuf contenant du JSON. */
class CastClient(host: String, port: Int) : Closeable {
    companion object {
        const val NS_CONN = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
        const val SENDER = "sender-rvtube"

        private fun varint(b: ByteArrayOutputStream, v: Int) {
            var x = v
            while (x and 0x7f.inv() != 0) { b.write((x and 0x7f) or 0x80); x = x ushr 7 }
            b.write(x)
        }

        private fun str(b: ByteArrayOutputStream, tag: Int, s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            b.write(tag); varint(b, bytes.size); b.write(bytes)
        }

        fun encode(src: String, dst: String, ns: String, payload: String): ByteArray {
            val b = ByteArrayOutputStream()
            b.write(0x08); varint(b, 0)          // protocol_version = CASTV2_1_0
            str(b, 0x12, src)                    // source_id
            str(b, 0x1a, dst)                    // destination_id
            str(b, 0x22, ns)                     // namespace
            b.write(0x28); varint(b, 0)          // payload_type = STRING
            str(b, 0x32, payload)                // payload_utf8
            return b.toByteArray()
        }

        class Msg(val src: String, val dst: String, val ns: String, val payload: String)

        fun decode(data: ByteArray): Msg? {
            val inp = ByteArrayInputStream(data)
            fun readVarint(): Long {
                var shift = 0; var r = 0L
                while (true) {
                    val c = inp.read(); if (c < 0) throw IOException("message tronqué")
                    r = r or ((c and 0x7f).toLong() shl shift)
                    if (c and 0x80 == 0) return r
                    shift += 7
                }
            }
            var src = ""; var dst = ""; var ns = ""; var payload: String? = null
            while (inp.available() > 0) {
                val key = readVarint().toInt()
                when (key and 7) {
                    0 -> readVarint()
                    2 -> {
                        val bytes = ByteArray(readVarint().toInt())
                        if (inp.read(bytes) != bytes.size && bytes.isNotEmpty()) return null
                        val s = String(bytes, Charsets.UTF_8)
                        when (key ushr 3) { 2 -> src = s; 3 -> dst = s; 4 -> ns = s; 6 -> payload = s }
                    }
                    else -> return null
                }
            }
            return Msg(src, dst, ns, payload ?: return null)
        }

        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private val trustAll = object : X509TrustManager {
            // Les Chromecast ont un certificat auto-signé : connexion sur le Wi-Fi local uniquement.
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
    }

    private val sock: SSLSocket
    private val out: DataOutputStream
    private val inp: DataInputStream
    @Volatile private var open = true
    var onMessage: ((ns: String, src: String, json: JSONObject) -> Unit)? = null
    var onClosed: (() -> Unit)? = null

    init {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trustAll), SecureRandom())
        val raw = Socket()   // connexion directe sur le Wi-Fi local (jamais par le VPN)
        raw.connect(InetSocketAddress(host, port), 6000)
        sock = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        sock.soTimeout = 0
        sock.startHandshake()
        out = DataOutputStream(sock.outputStream)
        inp = DataInputStream(sock.inputStream)
    }

    /** Adresse du téléphone sur le Wi-Fi, vue du Chromecast. */
    val localIp: String get() = sock.localAddress.hostAddress ?: ""

    fun send(ns: String, dst: String, payload: JSONObject) {
        val b = encode(SENDER, dst, ns, payload.toString())
        synchronized(out) { out.writeInt(b.size); out.write(b); out.flush() }
    }

    fun start() {
        thread(isDaemon = true, name = "cast-read") {
            try {
                while (open) {
                    val n = inp.readInt()
                    if (n <= 0 || n > 1 shl 20) break
                    val b = ByteArray(n); inp.readFully(b)
                    val m = decode(b) ?: continue
                    val j = try { JSONObject(m.payload) } catch (e: JSONException) { continue }
                    if (m.ns == NS_HEARTBEAT && j.optString("type") == "PING") {
                        try { send(NS_HEARTBEAT, m.src, JSONObject().put("type", "PONG")) } catch (_: IOException) {}
                        continue
                    }
                    onMessage?.invoke(m.ns, m.src, j)
                }
            } catch (_: Exception) {}
            if (open) { close(); onClosed?.invoke() }
        }
        thread(isDaemon = true, name = "cast-ping") {
            while (open) {
                try {
                    Thread.sleep(5000)
                    if (open) send(NS_HEARTBEAT, "receiver-0", JSONObject().put("type", "PING"))
                } catch (_: Exception) { break }
            }
        }
    }

    override fun close() {
        open = false
        try { sock.close() } catch (_: IOException) {}
    }
}

/** Ce qu'on envoie au Chromecast. */
class CastLoad(val url: String, val contentType: String, val live: Boolean = false)
class CastMedia(val title: String, val subtitle: String, val thumb: String?, val loads: List<CastLoad>)

/**
 * Session de diffusion en cours (une seule à la fois).
 * Lance le « Default Media Receiver » de Google sur le Chromecast et lui donne la vidéo à lire.
 */
object CastSession {
    private const val APP_ID = "CC1AD845"   // Default Media Receiver

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var requestId = 1

    @Volatile var device: CastDevice? = null; private set
    @Volatile var media: CastMedia? = null; private set
    @Volatile private var client: CastClient? = null
    @Volatile private var transportId: String? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var mediaSessionId: Int = -1
    @Volatile private var loadFailed = false

    @Volatile var playerState = ""; private set      // PLAYING, PAUSED, BUFFERING, IDLE
    @Volatile var idleReason = ""; private set       // FINISHED, ERROR…
    @Volatile var duration = 0.0; private set
    @Volatile var volume = 1.0; private set
    @Volatile private var time = 0.0
    @Volatile private var timeAt = 0L

    /** Appelé sur le fil principal à chaque changement. */
    var listener: (() -> Unit)? = null

    val active: Boolean get() = client != null

    /** Position actuelle en secondes (estimée entre deux nouvelles du Chromecast). */
    val position: Double
        get() = if (playerState == "PLAYING") time + (System.currentTimeMillis() - timeAt) / 1000.0 else time

    private fun notifyUi() = main.post { listener?.invoke() }

    private fun nextId() = synchronized(this) { requestId++ }

    /**
     * Connecte l'appareil et lance la lecture. Bloquant : à appeler hors du fil principal.
     * [build] reçoit l'adresse Wi-Fi du téléphone (pour le relais) et renvoie le média.
     */
    fun start(ctx: Context, d: CastDevice, build: (localIp: String) -> CastMedia) {
        stopQuietly()
        val c = CastClient(d.host, d.port)
        client = c; device = d
        transportId = null; sessionId = null; mediaSessionId = -1
        playerState = ""; idleReason = ""; time = 0.0; duration = 0.0
        c.onMessage = ::handle
        c.onClosed = { end() }
        c.start()
        try {
            c.send(CastClient.NS_CONN, "receiver-0", JSONObject().put("type", "CONNECT"))
            c.send(CastClient.NS_RECEIVER, "receiver-0",
                JSONObject().put("type", "LAUNCH").put("appId", APP_ID).put("requestId", nextId()))
            if (!waitFor(25_000) { transportId != null })
                throw IOException("L'appareil n'a pas lancé le lecteur Google Cast")
            c.send(CastClient.NS_CONN, transportId!!, JSONObject().put("type", "CONNECT"))

            val m = build(c.localIp)
            media = m
            var ok = false
            for (l in m.loads) {
                loadFailed = false; mediaSessionId = -1
                load(m, l)
                waitFor(40_000) { loadFailed || (mediaSessionId >= 0 && playerState in setOf("PLAYING", "PAUSED", "BUFFERING")) }
                if (!loadFailed && mediaSessionId >= 0) { ok = true; break }
            }
            if (!ok) throw IOException("L'appareil n'a pas pu lire cette vidéo")
            CastService.start(ctx)
            notifyUi()
        } catch (e: Exception) {
            stopQuietly()
            throw e
        }
    }

    private fun load(m: CastMedia, l: CastLoad) {
        val meta = JSONObject().put("metadataType", 0).put("title", m.title).put("subtitle", m.subtitle)
        if (m.thumb != null) meta.put("images", JSONArray().put(JSONObject().put("url", m.thumb)))
        val mediaJson = JSONObject()
            .put("contentId", l.url)
            .put("contentUrl", l.url)
            .put("streamType", if (l.live) "LIVE" else "BUFFERED")
            .put("contentType", l.contentType)
            .put("metadata", meta)
        client?.send(CastClient.NS_MEDIA, transportId ?: return, JSONObject()
            .put("type", "LOAD").put("requestId", nextId()).put("sessionId", sessionId)
            .put("media", mediaJson).put("autoplay", true).put("currentTime", 0))
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            if (cond()) return true
            if (client == null) return false
            Thread.sleep(100)
        }
        return false
    }

    private fun handle(ns: String, src: String, j: JSONObject) {
        when (ns) {
            CastClient.NS_RECEIVER -> if (j.optString("type") == "RECEIVER_STATUS") {
                val status = j.optJSONObject("status") ?: return
                status.optJSONObject("volume")?.let { volume = it.optDouble("level", volume) }
                val apps = status.optJSONArray("applications")
                var mine: JSONObject? = null
                if (apps != null) for (k in 0 until apps.length()) {
                    val a = apps.getJSONObject(k)
                    if (a.optString("appId") == APP_ID) mine = a
                }
                if (mine != null) {
                    transportId = mine.optString("transportId")
                    sessionId = mine.optString("sessionId")
                } else if (transportId != null) {
                    end()      // quelqu'un d'autre a pris la main sur l'appareil
                    return
                }
                notifyUi()
            }
            CastClient.NS_MEDIA -> when (j.optString("type")) {
                "MEDIA_STATUS" -> {
                    val arr = j.optJSONArray("status") ?: return
                    if (arr.length() == 0) return
                    val s = arr.getJSONObject(0)
                    mediaSessionId = s.optInt("mediaSessionId", mediaSessionId)
                    playerState = s.optString("playerState", playerState)
                    idleReason = s.optString("idleReason", "")
                    if (s.has("currentTime")) { time = s.optDouble("currentTime", time); timeAt = System.currentTimeMillis() }
                    s.optJSONObject("media")?.optDouble("duration")?.takeIf { !it.isNaN() && it > 0 }?.let { duration = it }
                    if (playerState == "IDLE" && idleReason == "ERROR") loadFailed = true
                    notifyUi()
                }
                "LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST" -> { loadFailed = true; notifyUi() }
            }
            CastClient.NS_CONN -> if (j.optString("type") == "CLOSE" && src == transportId) end()
        }
    }

    private fun mediaCmd(type: String, extra: JSONObject.() -> Unit = {}) = io.execute {
        val t = transportId ?: return@execute
        if (mediaSessionId < 0) return@execute
        try {
            client?.send(CastClient.NS_MEDIA, t, JSONObject().put("type", type)
                .put("requestId", nextId()).put("mediaSessionId", mediaSessionId).apply(extra))
        } catch (_: IOException) { end() }
    }

    fun play() = mediaCmd("PLAY")
    fun pause() = mediaCmd("PAUSE")
    fun refresh() = mediaCmd("GET_STATUS")

    fun seek(seconds: Double) {
        time = maxOf(0.0, if (duration > 0) minOf(seconds, duration) else seconds)
        timeAt = System.currentTimeMillis()
        mediaCmd("SEEK") { put("currentTime", time) }
    }

    fun setVolume(level: Double) = io.execute {
        volume = level.coerceIn(0.0, 1.0)
        try {
            client?.send(CastClient.NS_RECEIVER, "receiver-0", JSONObject().put("type", "SET_VOLUME")
                .put("requestId", nextId()).put("volume", JSONObject().put("level", volume)))
        } catch (_: IOException) { end() }
    }

    /** Arrête la lecture sur l'appareil et termine la session. */
    fun stop() = io.execute { stopQuietly() }

    private fun stopQuietly() {
        val c = client ?: return
        try {
            sessionId?.let {
                c.send(CastClient.NS_RECEIVER, "receiver-0",
                    JSONObject().put("type", "STOP").put("sessionId", it).put("requestId", nextId()))
            }
        } catch (_: Exception) {}
        end()
    }

    @Synchronized
    private fun end() {
        val c = client ?: return
        client = null
        c.close()
        transportId = null; sessionId = null; mediaSessionId = -1
        playerState = ""; media = null
        Relay.stop()
        CastService.stop(App.instance)
        notifyUi()
    }

    // ----- Préparation du média -----

    /**
     * Construit le média : flux DASH (meilleure qualité, jusqu'en 1080p, image et son séparés)
     * avec repli sur le MP4 « tout-en-un », ou le son seul pour une enceinte.
     */
    fun buildMedia(i: StreamInfo, localIp: String, video: Boolean): CastMedia {
        val thumb = Yt.bestThumb(i.thumbnails)
        val subtitle = i.uploaderName ?: ""
        if ((i.streamType == StreamType.LIVE_STREAM || i.streamType == StreamType.AUDIO_LIVE_STREAM) &&
            !i.hlsUrl.isNullOrEmpty()
        ) {
            return CastMedia(i.name, subtitle, thumb, listOf(CastLoad(i.hlsUrl, "application/x-mpegurl", live = true)))
        }
        val port = Relay.start()
        Relay.clear()
        val base = "http://$localIp:$port"
        val audio = Yt.bestAudio(i)
        val loads = mutableListOf<CastLoad>()

        if (!video) {
            if (audio != null) {
                Relay.put("a", Relay.Src(audio.content, Relay.lengthOf(audio.content, contentLength(audio)), "audio/mp4"))
                loads += CastLoad("$base/s/a", "audio/mp4")
            }
        } else {
            val videos = Yt.videoOnlyMp4(i, maxHeight = 1080).filter { it.indexEnd > 0 && it.initEnd > 0 }
            if (videos.isNotEmpty() && audio != null && audio.indexEnd > 0 && audio.initEnd > 0) {
                videos.forEachIndexed { k, v ->
                    Relay.put("v$k", Relay.Src(v.content, Relay.lengthOf(v.content, contentLength(v)), "video/mp4"))
                }
                Relay.put("a", Relay.Src(audio.content, Relay.lengthOf(audio.content, contentLength(audio)), "audio/mp4"))
                Relay.manifest = dash(i.duration, base, videos, audio)
                loads += CastLoad("$base/manifest.mpd", "application/dash+xml")
            }
            Yt.muxed(i).firstOrNull()?.let { m ->
                Relay.put("m", Relay.Src(m.content, Relay.lengthOf(m.content, contentLength(m)), "video/mp4"))
                loads += CastLoad("$base/s/m", "video/mp4")
            }
        }
        if (loads.isEmpty()) throw IOException("Aucun flux compatible avec cet appareil")
        return CastMedia(i.name, subtitle, thumb, loads)
    }

    private fun contentLength(s: VideoStream): Long = s.itagItem?.contentLength ?: -1
    private fun contentLength(s: AudioStream): Long = s.itagItem?.contentLength ?: -1

    private fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")

    private fun dash(durationSec: Long, base: String, videos: List<VideoStream>, audio: AudioStream): String {
        val d = "PT${maxOf(durationSec, 1)}S"
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\" ")
        sb.append("type=\"static\" mediaPresentationDuration=\"$d\" minBufferTime=\"PT2S\">\n")
        sb.append("<Period id=\"0\" start=\"PT0S\" duration=\"$d\">\n")
        sb.append("<AdaptationSet id=\"0\" contentType=\"video\" mimeType=\"video/mp4\" subsegmentAlignment=\"true\" subsegmentStartsWithSAP=\"1\">\n")
        videos.forEachIndexed { k, v ->
            val codec = v.codec ?: "avc1.640028"
            val bw = if (v.bitrate > 0) v.bitrate else 2_000_000
            val fps = if (v.fps > 0) " frameRate=\"${v.fps}\"" else ""
            sb.append("<Representation id=\"v$k\" codecs=\"${esc(codec)}\" bandwidth=\"$bw\" width=\"${v.width}\" height=\"${v.height}\"$fps>\n")
            sb.append("<BaseURL>$base/s/v$k</BaseURL>\n")
            sb.append("<SegmentBase indexRange=\"${v.indexStart}-${v.indexEnd}\"><Initialization range=\"${v.initStart}-${v.initEnd}\"/></SegmentBase>\n")
            sb.append("</Representation>\n")
        }
        sb.append("</AdaptationSet>\n")
        val acodec = audio.codec ?: "mp4a.40.2"
        val abw = if (audio.bitrate > 0) audio.bitrate else 128_000
        sb.append("<AdaptationSet id=\"1\" contentType=\"audio\" mimeType=\"audio/mp4\" subsegmentAlignment=\"true\" subsegmentStartsWithSAP=\"1\">\n")
        sb.append("<Representation id=\"a0\" codecs=\"${esc(acodec)}\" bandwidth=\"$abw\" audioSamplingRate=\"44100\">\n")
        sb.append("<AudioChannelConfiguration schemeIdUri=\"urn:mpeg:dash:23003:3:audio_channel_configuration:2011\" value=\"2\"/>\n")
        sb.append("<BaseURL>$base/s/a</BaseURL>\n")
        sb.append("<SegmentBase indexRange=\"${audio.indexStart}-${audio.indexEnd}\"><Initialization range=\"${audio.initStart}-${audio.initEnd}\"/></SegmentBase>\n")
        sb.append("</Representation>\n</AdaptationSet>\n</Period>\n</MPD>\n")
        return sb.toString()
    }
}
