package com.tubelibre.app

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.util.concurrent.TimeUnit

/** Pont HTTP entre NewPipeExtractor et OkHttp. */
object OkDownloader : Downloader() {

    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    /** Client HTTP de toute l'appli ; reconstruit quand le VPN est activé ou coupé. */
    @Volatile var client: OkHttpClient = build(null)
        private set

    fun rebuild(vpn: Vpn.Settings?) { client = build(vpn) }

    private fun build(vpn: Vpn.Settings?): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .apply { if (vpn != null) Vpn.configure(this, vpn) }
        .build()

    /** YouTube exige l'agent utilisateur du client qui a obtenu l'URL du flux. */
    fun userAgentFor(url: String): String = when {
        url.contains("c=VISIONOS") -> YoutubeParsingHelper.getVisionOsUserAgent(null)
        else -> BROWSER_UA
    }

    override fun execute(request: Request): Response {
        val data = request.dataToSend()
        val body = data?.toRequestBody()
        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .method(request.httpMethod(), body)
            .header("User-Agent", BROWSER_UA)
        for ((name, values) in request.headers()) {
            builder.removeHeader(name)
            for (v in values) builder.addHeader(name, v)
        }
        client.newCall(builder.build()).execute().use { r ->
            if (r.code == 429) throw ReCaptchaException("Trop de requêtes (429)", request.url())
            val text = r.body?.string()
            return Response(r.code, r.message, r.headers.toMultimap(), text, r.request.url.toString())
        }
    }
}
