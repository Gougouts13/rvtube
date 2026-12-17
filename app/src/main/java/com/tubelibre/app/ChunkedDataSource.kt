package com.tubelibre.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import kotlin.math.min

/**
 * Source de lecture HTTP passant par le client de l'appli (donc par le VPN s'il est actif).
 *
 * YouTube bride les requêtes "ouvertes" (bytes=0-) à peu près au débit de lecture.
 * Cette source découpe la lecture en requêtes bornées de [chunk] octets, servies à pleine vitesse.
 * Si le serveur ignore les plages (réponse 200), le contenu est simplement lu d'un bloc.
 */
@UnstableApi
class ChunkedDataSource(private val chunk: Long = 4L * 1024 * 1024) : BaseDataSource(true) {

    class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkedDataSource()
    }

    private var spec: DataSpec? = null
    private var pos = 0L
    private var end = -1L          // position de fin (exclue), -1 si inconnue
    private var chunkLeft = 0L
    private var whole = false      // le serveur a renvoyé tout le contenu d'un coup
    private var response: Response? = null
    private var body: InputStream? = null
    private var headers: Map<String, List<String>> = emptyMap()

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        transferInitializing(dataSpec)
        pos = dataSpec.position
        end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) pos + dataSpec.length else -1
        openChunk()
        transferStarted(dataSpec)
        return if (end >= 0) end - pos else C.LENGTH_UNSET.toLong()
    }

    private fun openChunk() {
        val s = spec!!
        closeResponse()
        val last = if (end >= 0) min(pos + chunk, end) - 1 else pos + chunk - 1
        val b = Request.Builder().url(s.uri.toString()).header("Range", "bytes=$pos-$last")
        for ((k, v) in s.httpRequestHeaders) b.header(k, v)
        val r = try {
            OkDownloader.client.newCall(b.build()).execute()
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException(e, s,
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        if (r.code != 200 && r.code != 206) {
            val code = r.code; val msg = r.message; val h = r.headers.toMultimap()
            r.close()
            throw HttpDataSource.InvalidResponseCodeException(code, msg, null, h, s, ByteArray(0))
        }
        response = r
        headers = r.headers.toMultimap()
        body = r.body!!.byteStream()
        if (r.code == 200) {
            // Plage ignorée : tout le fichier arrive ; on saute jusqu'à la position voulue
            whole = true
            var toSkip = pos
            while (toSkip > 0) {
                val n = body!!.skip(toSkip)
                if (n <= 0) break
                toSkip -= n
            }
            val len = r.body!!.contentLength()
            if (end < 0 && len >= 0) end = len
            chunkLeft = Long.MAX_VALUE
        } else {
            whole = false
            val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
            if (end < 0 && total != null) end = total
            chunkLeft = last - pos + 1
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (end in 0..pos) return C.RESULT_END_OF_INPUT
        if (chunkLeft <= 0) openChunk()
        val n = try {
            body!!.read(buffer, offset, min(length.toLong(), chunkLeft).toInt())
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException(e, spec!!,
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                HttpDataSource.HttpDataSourceException.TYPE_READ)
        }
        if (n < 0) {
            // Fin du morceau plus tôt que prévu : soit fin du fichier, soit on enchaîne.
            if (whole || end < 0 || pos >= end) return C.RESULT_END_OF_INPUT
            chunkLeft = 0
            return read(buffer, offset, length)
        }
        pos += n
        chunkLeft -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = headers

    private fun closeResponse() {
        try { response?.close() } catch (_: Exception) {}
        response = null; body = null
    }

    override fun close() {
        val wasOpen = spec != null
        closeResponse()
        spec = null
        if (wasOpen) transferEnded()
    }
}
