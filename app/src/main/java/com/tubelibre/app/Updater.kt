package com.tubelibre.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Mises à jour : interroge la dernière « release » du dépôt GitHub de l'appli
 * (fabriquée automatiquement chaque jour si YouTube a changé), télécharge l'APK et l'installe.
 */
object Updater {

    data class Release(val versionCode: Int, val versionName: String, val apkUrl: String, val notes: String)

    val configured get() = BuildConfig.UPDATE_REPO.isNotBlank()

    /** Dernière version publiée, ou null si rien n'est publié. */
    fun latest(): Release? {
        if (!configured) return null
        val req = Request.Builder()
            .url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "RVTube")
            .build()
        OkDownloader.client.newCall(req).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw IOException("GitHub HTTP ${r.code}")
            val j = JSONObject(r.body!!.string())
            val code = j.getString("tag_name").removePrefix("v").toIntOrNull() ?: return null
            val assets = j.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
            return Release(code, j.optString("name", "v$code"), apk.getString("browser_download_url"),
                j.optString("body", ""))
        }
    }

    fun isNewer(r: Release) = r.versionCode > BuildConfig.VERSION_CODE

    /** Télécharge l'APK (progression 0..100) puis lance l'installation. */
    fun downloadAndInstall(ctx: Context, r: Release, onProgress: (Int) -> Unit) {
        val file = File(ctx.cacheDir, "update.apk")
        val req = Request.Builder().url(r.apkUrl).header("User-Agent", "RVTube").build()
        OkDownloader.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Téléchargement HTTP ${resp.code}")
            val body = resp.body!!
            val total = body.contentLength()
            file.outputStream().use { out ->
                body.byteStream().use { inp ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress((done * 100 / total).toInt())
                    }
                }
            }
        }

        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("rvtube.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val pi = PendingIntent.getBroadcast(
                ctx, id, Intent(ctx, InstallReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            session.commit(pi.intentSender)
        }
    }
}

/** Reçoit le résultat de l'installation ; affiche la confirmation Android quand elle est demandée. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> Toast.makeText(
                ctx, "Mise à jour échouée : " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""),
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
