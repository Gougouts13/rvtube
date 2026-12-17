package com.tubelibre.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.activity.OnBackPressedCallback
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import com.google.android.material.button.MaterialButton
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object { const val EXTRA_URL = "url" }

    private lateinit var playerView: PlayerView
    private lateinit var details: View
    private lateinit var progress: ProgressBar
    private var player: ExoPlayer? = null
    private var info: StreamInfo? = null
    private val related = VideoAdapter { openOther(it.url) }

    private var isTv = false
    private var tvFullscreen = false
    private val exitFullscreenOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setTvFullscreen(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isTv = Tv.isTv(this)
        setContentView(if (isTv) R.layout.activity_player_tv else R.layout.activity_player)
        onBackPressedDispatcher.addCallback(this, exitFullscreenOnBack)
        playerView = findViewById(R.id.player_view)
        details = findViewById(R.id.details)
        progress = findViewById(R.id.progress)

        val rv = findViewById<RecyclerView>(R.id.related)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = related

        findViewById<Button>(R.id.btn_download).setOnClickListener { showDownloadChoices() }
        findViewById<Button>(R.id.btn_share).setOnClickListener {
            val url = info?.url ?: return@setOnClickListener
            startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null))
        }

        findViewById<View?>(R.id.btn_cast)?.let { b ->
            if (isTv) b.visibility = View.GONE else b.setOnClickListener { onCastClick() }
        }

        if (isTv) {
            playerView.setFullscreenButtonClickListener { setTvFullscreen(!tvFullscreen) }
            playerView.setOnClickListener { if (!tvFullscreen) setTvFullscreen(true) }
            findViewById<Button>(R.id.btn_fullscreen).setOnClickListener { setTvFullscreen(true) }
            Tv.highlightOnFocus(findViewById(R.id.btn_fullscreen), findViewById(R.id.btn_download), findViewById(R.id.btn_share))
            setTvFullscreen(false)
        } else {
            playerView.setFullscreenButtonClickListener { full ->
                requestedOrientation = if (full) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            applyLayout(resources.configuration)
        }
        load(intent.getStringExtra(EXTRA_URL) ?: return finish())
    }

    private fun openOther(url: String) {
        player?.pause()
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(EXTRA_URL, url))
    }

    private fun load(url: String) {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val i = withContext(Dispatchers.IO) { Yt.stream(url) }
                info = i
                showInfo(i)
                startPlayback(i)
            } catch (e: Exception) {
                findViewById<TextView>(R.id.title).text = "Impossible de charger la vidéo"
                findViewById<TextView>(R.id.subtitle).text = (e.message ?: e.javaClass.simpleName) +
                    "\n\nSi cela se reproduit sur toutes les vidéos, YouTube a peut-être changé : revenez à l'accueil et appuyez sur le bouton Mise à jour (flèches)."
            } finally {
                progress.visibility = View.GONE
            }
        }
    }

    private fun showInfo(i: StreamInfo) {
        findViewById<TextView>(R.id.title).text = i.name
        val views = if (i.viewCount >= 0) " · %,d vues".format(i.viewCount).replace(',', ' ') else ""
        findViewById<TextView>(R.id.subtitle).text = (i.uploaderName ?: "") + views
        related.set(Yt.toVideos(i.relatedItems ?: emptyList()))
    }

    private val dataSourceFactory: DataSource.Factory by lazy {
        ResolvingDataSource.Factory(ChunkedDataSource.Factory()) { spec ->
            spec.withAdditionalHeaders(mapOf("User-Agent" to OkDownloader.userAgentFor(spec.uri.toString())))
        }
    }

    private fun progressive(url: String): MediaSource =
        ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(MediaItem.fromUri(Uri.parse(url)))

    private fun startPlayback(i: StreamInfo) {
        val source: MediaSource? = when {
            (i.streamType == StreamType.LIVE_STREAM || i.streamType == StreamType.AUDIO_LIVE_STREAM)
                && !i.hlsUrl.isNullOrEmpty() ->
                HlsMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(MediaItem.fromUri(i.hlsUrl))
            else -> {
                val video = Yt.videoOnlyMp4(i, maxHeight = 1080).firstOrNull()
                val audio = Yt.bestAudio(i)
                if (video != null && audio != null)
                    MergingMediaSource(progressive(video.content), progressive(audio.content))
                else Yt.muxed(i).firstOrNull()?.let { progressive(it.content) }
            }
        }
        if (source == null) {
            Toast.makeText(this, "Aucun flux lisible trouvé", Toast.LENGTH_LONG).show(); return
        }
        val p = ExoPlayer.Builder(this).build()
        player = p
        playerView.player = p
        // Empêche la mise en veille de l'écran tant que la vidéo est en lecture
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        })
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        if (isTv) setTvFullscreen(true)   // sur la télé, la vidéo démarre en plein écran
    }

    /**
     * Téléviseur : plein écran (télécommande = commandes du lecteur, Retour = sortir)
     * ou vue détaillée (vidéo + boutons + « À suivre », navigation aux flèches).
     */
    private fun setTvFullscreen(full: Boolean) {
        tvFullscreen = full
        exitFullscreenOnBack.isEnabled = full
        val gone = if (full) View.GONE else View.VISIBLE
        details.visibility = gone
        findViewById<View>(R.id.side).visibility = gone
        val lp = playerView.layoutParams
        val d = resources.displayMetrics.density
        if (full) {
            findViewById<View>(android.R.id.content).setPadding(0, 0, 0, 0)
            lp.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            playerView.useController = true
            playerView.requestFocus()
        } else {
            Tv.applySafeMargins(this)
            val column = (resources.displayMetrics.widthPixels - (96 + 16) * d) * 2 / 3
            // 16:9, mais en laissant ~240 dp sous la vidéo pour le titre et les boutons
            val maxH = resources.displayMetrics.heightPixels - (54 + 240) * d
            lp.height = minOf(column * 9 / 16, maxH).toInt()
            playerView.useController = false
            findViewById<View>(R.id.btn_fullscreen).requestFocus()
        }
        playerView.layoutParams = lp
    }

    private fun showDownloadChoices() {
        val i = info ?: return
        // Android 8/9 : il faut la permission de stockage pour écrire dans Téléchargements
        if (android.os.Build.VERSION.SDK_INT < 29 && Destination.isDefault(this) &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
            Toast.makeText(this, "Autorisez l'accès au stockage, puis appuyez de nouveau sur Télécharger", Toast.LENGTH_LONG).show()
            return
        }
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        val audio = Yt.bestAudio(i)

        if (audio != null) {
            for (v in Yt.videoOnlyMp4(i)) {
                labels += "Vidéo ${v.resolution} (MP4)"
                actions += { DownloadService.start(this, i.name, DownloadService.Job.Merge(v.content, audio.content)) }
            }
        }
        for (v in Yt.muxed(i)) {
            labels += "Vidéo ${v.resolution} (MP4, rapide)"
            actions += { DownloadService.start(this, i.name, DownloadService.Job.Single(v.content, "mp4", "video/mp4")) }
        }
        if (audio != null) {
            labels += "Audio seul (M4A)"
            actions += { DownloadService.start(this, i.name, DownloadService.Job.Single(audio.content, "m4a", "audio/mp4")) }
        }
        if (labels.isEmpty()) {
            Toast.makeText(this, "Aucun format téléchargeable", Toast.LENGTH_LONG).show(); return
        }
        val head = layoutInflater.inflate(android.R.layout.simple_list_item_2, null).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad / 3)
            findViewById<TextView>(android.R.id.text1).apply { text = "Télécharger"; textSize = 20f }
            findViewById<TextView>(android.R.id.text2).text = "Vers : " + Destination.label(this@PlayerActivity)
        }
        MaterialAlertDialogBuilder(this)
            .setCustomTitle(head)
            .setItems(labels.toTypedArray()) { _, which ->
                actions[which]()
                Toast.makeText(this, "Téléchargement lancé vers " + Destination.label(this) + " (voir les notifications)", Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("Changer la destination") { _, _ -> showDestinationChoices() }
            .setNegativeButton("Annuler", null)
            .show()
    }

    // ----- Diffusion sur Chromecast -----

    private var castDialog: androidx.appcompat.app.AlertDialog? = null

    private fun onCastClick() {
        if (CastSession.active) showCastControls() else showCastPicker()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun showCastPicker() {
        val i = info ?: run {
            Toast.makeText(this, "Attendez que la vidéo soit chargée", Toast.LENGTH_SHORT).show(); return
        }
        val devices = mutableListOf<CastDevice>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        val msg = TextView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            text = "Recherche des Chromecast sur le Wi-Fi…"
        }
        val list = ListView(this).apply { this.adapter = adapter }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(msg); addView(list)
        }
        lateinit var discovery: CastDiscovery
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Caster sur…")
            .setView(box)
            .setNegativeButton("Annuler", null)
            .setOnDismissListener { discovery.stop() }
            .show()
        discovery = CastDiscovery(this) { found ->
            devices.clear(); devices.addAll(found)
            adapter.clear()
            adapter.addAll(found.map { it.name + if (it.video) "" else "  (son seul)" })
            if (found.isNotEmpty()) msg.text = "Choisissez l'appareil :"
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val d = devices.getOrNull(pos) ?: return@setOnItemClickListener
            dlg.dismiss()
            startCast(i, d)
        }
        discovery.start()
        Handler(Looper.getMainLooper()).postDelayed({
            if (dlg.isShowing && devices.isEmpty()) msg.text =
                "Aucun Chromecast trouvé pour l'instant.\nLe téléphone doit être sur le même Wi-Fi que le Chromecast (pas en 4G)."
        }, 8000)
    }

    private fun startCast(i: StreamInfo, d: CastDevice) {
        player?.pause()
        val wait = MaterialAlertDialogBuilder(this)
            .setTitle(d.name)
            .setMessage("Connexion et préparation de la vidéo…")
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    CastSession.start(applicationContext, d) { ip -> CastSession.buildMedia(i, ip, d.video) }
                    null
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            wait.dismiss()
            if (err == null) showCastControls()
            else MaterialAlertDialogBuilder(this@PlayerActivity)
                .setTitle("Diffusion impossible")
                .setMessage(err + "\n\nVérifiez que le Chromecast est allumé et sur le même Wi-Fi que le téléphone.")
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun fmt(sec: Double): String {
        val s = sec.toLong().coerceAtLeast(0)
        val h = s / 3600; val m = (s % 3600) / 60; val r = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, r) else "%d:%02d".format(m, r)
    }

    /** Télécommande de la diffusion en cours. */
    private fun showCastControls() {
        if (!CastSession.active) return
        castDialog?.dismiss()
        val head = TextView(this).apply { textSize = 16f; setPadding(0, 0, 0, dp(8)) }
        val time = TextView(this).apply { textSize = 14f }
        val seek = SeekBar(this).apply { max = 1000 }
        fun button(label: String, onClick: () -> Unit) = MaterialButton(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4); marginEnd = dp(4)
            }
        }
        val playBtn = button("Pause") {
            if (CastSession.playerState == "PLAYING") CastSession.pause() else CastSession.play()
        }
        val row1 = LinearLayout(this).apply {
            addView(button("−10 s") { CastSession.seek(CastSession.position - 10) })
            addView(playBtn)
            addView(button("+30 s") { CastSession.seek(CastSession.position + 30) })
        }
        val row2 = LinearLayout(this).apply {
            addView(button("Volume −") { CastSession.setVolume(CastSession.volume - 0.1) })
            addView(button("Volume +") { CastSession.setVolume(CastSession.volume + 0.1) })
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(head); addView(time); addView(seek); addView(row1); addView(row2)
        }
        var dragging = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser && CastSession.duration > 0)
                    time.text = fmt(p / 1000.0 * CastSession.duration) + " / " + fmt(CastSession.duration)
            }
            override fun onStartTrackingTouch(sb: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                dragging = false
                if (CastSession.duration > 0) CastSession.seek(sb.progress / 1000.0 * CastSession.duration)
            }
        })
        val handler = Handler(Looper.getMainLooper())
        var dlg: androidx.appcompat.app.AlertDialog? = null
        fun update() {
            if (!CastSession.active) { dlg?.dismiss(); return }
            head.text = "Sur « " + (CastSession.device?.name ?: "") + " »\n" + (CastSession.media?.title ?: "")
            val state = when (CastSession.playerState) {
                "PLAYING" -> "Lecture"; "PAUSED" -> "En pause"; "BUFFERING" -> "Chargement…"
                "IDLE" -> if (CastSession.idleReason == "FINISHED") "Terminé" else "Arrêté"
                else -> "Préparation…"
            }
            val dur = CastSession.duration
            if (!dragging) {
                time.text = state + " · " + fmt(CastSession.position) + (if (dur > 0) " / " + fmt(dur) else "")
                if (dur > 0) seek.progress = (CastSession.position / dur * 1000).toInt().coerceIn(0, 1000)
            }
            playBtn.text = if (CastSession.playerState == "PLAYING") "Pause" else "Lecture"
        }
        var ticks = 0
        val tick = object : Runnable {
            override fun run() {
                update()
                if (++ticks % 3 == 0) CastSession.refresh()
                handler.postDelayed(this, 1000)
            }
        }
        dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Diffusion en cours")
            .setView(box)
            .setPositiveButton("Fermer", null)
            .setNegativeButton("Arrêter la diffusion") { _, _ -> CastSession.stop() }
            .setOnDismissListener {
                handler.removeCallbacks(tick)
                CastSession.listener = null
                castDialog = null
            }
            .show()
        castDialog = dlg
        CastSession.listener = { update() }
        tick.run()
    }

    /** Choix de l'endroit où ranger les téléchargements (mémoire interne, clé USB, autre dossier). */
    private fun showDestinationChoices() = Destination.showDialog(this) { showDownloadChoices() }

    @Deprecated("API Android")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (Destination.onResult(this, requestCode, resultCode, data)) showDownloadChoices()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isTv) applyLayout(newConfig)
    }

    /** Plein écran en paysage, 16:9 en portrait. */
    private fun applyLayout(cfg: Configuration) {
        val landscape = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE
        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        val lp = playerView.layoutParams
        if (landscape) {
            details.visibility = View.GONE
            lp.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            details.visibility = View.VISIBLE
            lp.height = resources.displayMetrics.widthPixels * 9 / 16
            ctl.show(WindowInsetsCompat.Type.systemBars())
        }
        playerView.layoutParams = lp
        playerView.setBackgroundColor(ContextCompat.getColor(this, android.R.color.black))
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        castDialog?.dismiss()
        player?.release()
        player = null
        super.onDestroy()
    }
}
