package com.tubelibre.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        NewPipe.init(OkDownloader, Localization("fr", "FR"), ContentCountry("FR"))

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(DownloadService.CHANNEL, "Téléchargements", NotificationManager.IMPORTANCE_LOW)
        )
    }
}
