package com.tubelibre.app

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Télécharge en arrière-plan, par morceaux (YouTube bride les gros téléchargements d'un bloc),
 * fusionne vidéo + audio si besoin, puis range le fichier dans Téléchargements/RV Tube.
 */
class DownloadService : Service() {

    sealed class Job : java.io.Serializable {
        data class Single(val url: String, val ext: String, val mime: String) : Job()
        data class Merge(val videoUrl: String, val audioUrl: String) : Job()
    }

    companion object {
        const val CHANNEL = "downloads"
        private const val FG_ID = 1
        private const val CHUNK = 5L * 1024 * 1024
        private val nextId = AtomicInteger(100)

        fun start(ctx: Context, title: String, job: Job) {
            ctx.startForegroundService(
                Intent(ctx, DownloadService::class.java).putExtra("title", title).putExtra("job", job)
            )
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        val n = notif("Téléchargement en cours…", null, 0, true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(FG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(FG_ID, n)
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra("title") ?: "video"
        val job = intent?.getSerializableExtra("job") as? Job
        if (job == null) { if (pending.get() == 0) stopSelf(); return START_NOT_STICKY }
        pending.incrementAndGet()
        executor.execute {
            val id = nextId.getAndIncrement()
            try {
                run(id, title, job)
            } catch (e: Exception) {
                nm.notify(id, notif("Échec : $title", e.message, -1, false))
            } finally {
                if (pending.decrementAndGet() == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun run(id: Int, title: String, job: Job) {
        val name = safeName(title)
        val tmp = File(cacheDir, "dl_$id").apply { mkdirs() }
        var where = ""
        try {
            when (job) {
                is Job.Single -> {
                    val f = File(tmp, "file.${job.ext}")
                    fetch(job.url, f) { p -> progress(id, title, p) }
                    where = publish(f, "$name.${job.ext}", job.mime)
                }
                is Job.Merge -> {
                    val v = File(tmp, "v.mp4"); val a = File(tmp, "a.m4a"); val out = File(tmp, "out.mp4")
                    fetch(job.videoUrl, v) { p -> progress(id, title, p * 85 / 100) }
                    fetch(job.audioUrl, a) { p -> progress(id, title, 85 + p * 10 / 100) }
                    nm.notify(id, notif(title, "Assemblage vidéo + son…", 97, true))
                    mux(v, a, out)
                    where = publish(out, "$name.mp4", "video/mp4")
                }
            }
            nm.notify(id, notif("Terminé : $title", where, -1, false))
        } finally {
            tmp.deleteRecursively()
        }
    }

    private var lastPct = -1
    private fun progress(id: Int, title: String, pct: Int) {
        if (pct == lastPct) return
        lastPct = pct
        nm.notify(id, notif(title, "$pct %", pct, true))
    }

    /** Téléchargement HTTP par plages de 5 Mo. */
    private fun fetch(url: String, dest: File, onProgress: (Int) -> Unit) {
        var pos = 0L
        var total = -1L
        dest.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (total < 0 || pos < total) {
                val req = Request.Builder().url(url)
                    .header("User-Agent", OkDownloader.userAgentFor(url))
                    .header("Range", "bytes=$pos-${pos + CHUNK - 1}")
                    .build()
                var fullBody = false
                OkDownloader.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    if (r.code == 206) {
                        val cr = r.header("Content-Range")
                        if (total < 0) total = cr?.substringAfter('/')?.toLongOrNull() ?: -1
                    } else {
                        fullBody = true
                        total = r.body?.contentLength() ?: -1
                    }
                    val before = pos
                    r.body!!.byteStream().use { inp ->
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            pos += n
                            if (total > 0) onProgress((pos * 100 / total).toInt())
                        }
                    }
                    if (pos == before) throw IOException("Flux vide")
                }
                if (fullBody || total < 0) break
            }
        }
    }

    /** Assemble la piste vidéo et la piste audio dans un seul MP4. */
    private fun mux(video: File, audio: File, out: File) {
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val ex = listOf(video, audio).map { f -> MediaExtractor().apply { setDataSource(f.path) } }
        try {
            val tracks = ex.mapIndexed { i, e ->
                val prefix = if (i == 0) "video/" else "audio/"
                val t = (0 until e.trackCount).first {
                    e.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)!!.startsWith(prefix)
                }
                e.selectTrack(t)
                muxer.addTrack(e.getTrackFormat(t))
            }
            muxer.start()
            val buf = ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            ex.forEachIndexed { i, e ->
                while (true) {
                    val size = e.readSampleData(buf, 0)
                    if (size < 0) break
                    val flags = if (e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                        MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, e.sampleTime, flags)
                    muxer.writeSampleData(tracks[i], buf, info)
                    e.advance()
                }
            }
            muxer.stop()
        } finally {
            muxer.release()
            ex.forEach { it.release() }
        }
    }

    /** Copie le fichier vers la destination choisie (par défaut Téléchargements/RV Tube). */
    private fun publish(file: File, displayName: String, mime: String): String {
        if (!Destination.isDefault(this)) {
            try {
                return "Dans " + Destination.write(this, file, displayName, mime)
            } catch (e: Exception) {
                // Clé USB retirée, accès refusé… : on enregistre quand même dans la mémoire interne
                publishDefault(file, displayName, mime)
                return "Destination indisponible (${e.message}) : enregistré dans Téléchargements/RV Tube"
            }
        }
        publishDefault(file, displayName, mime)
        return "Dans Téléchargements/RV Tube"
    }

    private fun publishDefault(file: File, displayName: String, mime: String) {
        if (Build.VERSION.SDK_INT >= 29) publishMediaStore(file, displayName, mime)
        else publishLegacy(file, displayName, mime)
    }

    /** Android 8 et 9 (ex. téléviseurs Sony 2018) : écriture directe, permission de stockage requise. */
    @Suppress("DEPRECATION")
    private fun publishLegacy(file: File, displayName: String, mime: String) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "RV Tube")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Impossible de créer ${dir.path}")
        var dest = File(dir, displayName)
        var i = 2
        while (dest.exists()) { dest = File(dir, displayName.replaceAfterLast('.', "").dropLast(1) + " ($i)." + displayName.substringAfterLast('.')); i++ }
        file.copyTo(dest)
        MediaScannerConnection.scanFile(this, arrayOf(dest.path), arrayOf(mime), null)
    }

    /** Android 10+ : MediaStore, aucune permission requise. */
    @androidx.annotation.RequiresApi(29)
    private fun publishMediaStore(file: File, displayName: String, mime: String) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RV Tube")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Impossible de créer le fichier")
        contentResolver.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }

    private fun safeName(s: String) =
        s.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_").trim().take(100).ifEmpty { "video" }

    private fun notif(title: String, text: String?, pct: Int, ongoing: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(if (ongoing) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .apply { if (pct >= 0) setProgress(100, pct, false) }
            .build()

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
