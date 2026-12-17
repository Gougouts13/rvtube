package com.tubelibre.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.Call
import okhttp3.Request
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization

class App : Application(), ImageLoaderFactory {
    companion object {
        lateinit var instance: App
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Vpn.init(this)
        NewPipe.init(OkDownloader, Localization("fr", "FR"), ContentCountry("FR"))

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(DownloadService.CHANNEL, "Téléchargements", NotificationManager.IMPORTANCE_LOW)
        )
        CastService.createChannel(this)
    }

    /** Les miniatures passent aussi par le client de l'appli (donc par le VPN s'il est actif). */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .callFactory(object : Call.Factory {
            override fun newCall(request: Request): Call = OkDownloader.client.newCall(request)
        })
        .build()
}
