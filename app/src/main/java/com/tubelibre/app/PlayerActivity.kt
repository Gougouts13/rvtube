package com.tubelibre.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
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

        playerView.setFullscreenButtonClickListener { full ->
            requestedOrientation = if (full) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        applyLayout(resources.configuration)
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
                HlsMediaSource.Factory(DefaultHttpDataSource.Factory().setUserAgent(OkDownloader.BROWSER_UA))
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
    }

    private fun showDownloadChoices() {
        val i = info ?: return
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
        MaterialAlertDialogBuilder(this)
            .setTitle("Télécharger")
            .setItems(labels.toTypedArray()) { _, which ->
                actions[which]()
                Toast.makeText(this, "Téléchargement lancé (voir les notifications)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout(newConfig)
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
        player?.release()
        player = null
        super.onDestroy()
    }
}
