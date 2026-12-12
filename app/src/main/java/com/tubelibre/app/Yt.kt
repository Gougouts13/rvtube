package com.tubelibre.app

import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler

data class VideoItem(
    val url: String,
    val title: String,
    val channel: String,
    val durationSec: Long,
    val thumb: String?,
)

/** Accès à YouTube via NewPipeExtractor (aucune publicité n'est jamais chargée). */
object Yt {
    private val service get() = ServiceList.YouTube

    class SearchResult(val items: List<VideoItem>, val nextPage: Page?, val handler: SearchQueryHandler)

    fun search(query: String): SearchResult {
        val handler = service.searchQHFactory.fromQuery(
            query, listOf(YoutubeSearchQueryHandlerFactory.VIDEOS), ""
        )
        val info = SearchInfo.getInfo(service, handler)
        return SearchResult(toVideos(info.relatedItems), info.nextPage, handler)
    }

    fun more(prev: SearchResult): SearchResult {
        val page = SearchInfo.getMoreItems(service, prev.handler, prev.nextPage)
        return SearchResult(toVideos(page.items), page.nextPage, prev.handler)
    }

    fun stream(url: String): StreamInfo = StreamInfo.getInfo(service, url)

    fun toVideos(items: List<InfoItem>): List<VideoItem> = items.filterIsInstance<StreamInfoItem>().map {
        VideoItem(it.url, it.name, it.uploaderName ?: "", it.duration, bestThumb(it.thumbnails))
    }

    fun bestThumb(list: List<Image>): String? =
        list.filter { it.height in 1..720 }.maxByOrNull { it.height }?.url ?: list.firstOrNull()?.url

    // ----- Choix des flux -----

    private fun VideoStream.isAvcMp4() =
        format == MediaFormat.MPEG_4 && (codec?.startsWith("avc") ?: true)

    private fun isProgressive(d: DeliveryMethod) = d == DeliveryMethod.PROGRESSIVE_HTTP

    /** Meilleure piste audio AAC (M4A), piste originale de préférence. */
    fun bestAudio(info: StreamInfo): AudioStream? {
        val all = info.audioStreams.filter { isProgressive(it.deliveryMethod) && it.isUrl }
        val original = all.filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
            .ifEmpty { all }
        return original.filter { it.format == MediaFormat.M4A }.maxByOrNull { it.averageBitrate }
            ?: original.maxByOrNull { it.averageBitrate }
    }

    /** Flux vidéo seuls (H.264/MP4), un par hauteur, du meilleur au moins bon. */
    fun videoOnlyMp4(info: StreamInfo, maxHeight: Int = 2160): List<VideoStream> =
        info.videoOnlyStreams
            .filter { isProgressive(it.deliveryMethod) && it.isUrl && it.isAvcMp4() && it.height in 1..maxHeight }
            .sortedWith(compareByDescending<VideoStream> { it.height }.thenByDescending { it.fps })
            .distinctBy { it.height }

    /** Flux vidéo avec son déjà intégré (souvent 360p). */
    fun muxed(info: StreamInfo): List<VideoStream> =
        info.videoStreams.filter { isProgressive(it.deliveryMethod) && it.isUrl }
            .sortedByDescending { it.height }

    fun formatDuration(sec: Long): String {
        if (sec <= 0) return "EN DIRECT"
        val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
