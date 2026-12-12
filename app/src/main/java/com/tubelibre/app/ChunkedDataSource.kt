package com.tubelibre.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import kotlin.math.min

/**
 * YouTube bride les requêtes "ouvertes" (bytes=0-) à peu près au débit de lecture.
 * Cette source découpe la lecture en requêtes bornées de [chunk] octets, servies à pleine vitesse.
 */
@UnstableApi
class ChunkedDataSource(private val chunk: Long = 4L * 1024 * 1024) : DataSource {

    class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkedDataSource()
    }

    private val upstream = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(20_000)
        .createDataSource()

    private var spec: DataSpec? = null
    private var pos = 0L
    private var end = -1L          // position de fin (exclue), -1 si inconnue
    private var chunkLeft = 0L
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        pos = dataSpec.position
        end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) pos + dataSpec.length else -1
        openChunk()
        if (end < 0) {
            val cr = upstream.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull()
            val total = cr?.substringAfter('/')?.toLongOrNull()
            if (total != null) end = total
        }
        return if (end >= 0) end - pos else C.LENGTH_UNSET.toLong()
    }

    private fun openChunk() {
        val s = spec!!
        val len = if (end >= 0) min(chunk, end - pos) else chunk
        if (upstreamOpen) upstream.close()
        val opened = upstream.open(s.subrange(pos - s.position, len))
        upstreamOpen = true
        chunkLeft = if (opened == C.LENGTH_UNSET.toLong()) len else opened
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (end in 0..pos) return C.RESULT_END_OF_INPUT
        if (chunkLeft <= 0) openChunk()
        val n = upstream.read(buffer, offset, min(length.toLong(), chunkLeft).toInt())
        if (n == C.RESULT_END_OF_INPUT) {
            // Fin du morceau plus tôt que prévu : soit fin du fichier, soit on enchaîne.
            if (end < 0 || pos >= end) return C.RESULT_END_OF_INPUT
            chunkLeft = 0
            return read(buffer, offset, length)
        }
        pos += n
        chunkLeft -= n
        return n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
        spec = null
    }
}
