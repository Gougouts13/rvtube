package com.tubelibre.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var input: EditText
    private lateinit var progress: ProgressBar
    private lateinit var message: TextView
    private lateinit var list: RecyclerView
    private val adapter = VideoAdapter { openVideo(it.url) }

    private var current: Yt.SearchResult? = null
    private var loadingMore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        input = findViewById(R.id.search_input)
        progress = findViewById(R.id.progress)
        message = findViewById(R.id.message)
        list = findViewById(R.id.results)

        // Téléviseur : grille de 2 colonnes et marges de sécurité ; téléphone : liste simple
        val tv = Tv.isTv(this)
        if (tv) {
            Tv.applySafeMargins(this)
            Tv.highlightOnFocus(findViewById(R.id.search_button), findViewById(R.id.folder_button), findViewById(R.id.vpn_button), findViewById(R.id.update_button))
            // Télécommande : flèche droite en fin de texte -> boutons ; flèche bas -> résultats
            input.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when {
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && input.selectionEnd >= input.text.length ->
                        findViewById<View>(R.id.search_button).requestFocus()
                    keyCode == KeyEvent.KEYCODE_DPAD_DOWN && adapter.itemCount > 0 -> {
                        list.getChildAt(0)?.requestFocus() ?: false
                    }
                    else -> false
                }
            }
        }
        val lm = if (tv) androidx.recyclerview.widget.GridLayoutManager(this, 2) else LinearLayoutManager(this)
        list.layoutManager = lm
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && lm.findLastVisibleItemPosition() >= adapter.itemCount - 5) loadMore()
            }
        })

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) { search(); true } else false
        }
        findViewById<ImageButton>(R.id.search_button).setOnClickListener { search() }

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        handleIntent(intent)

        findViewById<ImageButton>(R.id.update_button).setOnClickListener { checkUpdate(manual = true) }
        findViewById<ImageButton>(R.id.folder_button).setOnClickListener { Destination.showDialog(this) {} }
        findViewById<ImageButton>(R.id.vpn_button).setOnClickListener { Vpn.showDialog(this) { showVpnState() } }
        showVpnState()
        // Vérification automatique, au plus une fois par jour
        val prefs = getSharedPreferences("rvtube", MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("lastCheck", 0) > 24 * 3600_000L) {
            prefs.edit().putLong("lastCheck", System.currentTimeMillis()).apply()
            checkUpdate(manual = false)
        }
    }

    // ----- Mises à jour -----

    private fun checkUpdate(manual: Boolean) {
        if (!Updater.configured) {
            if (manual) alert("Mise à jour", "Les mises à jour automatiques ne sont pas encore configurées.")
            return
        }
        val waiting = if (manual) MaterialAlertDialogBuilder(this)
            .setMessage("Recherche d'une mise à jour…").setCancelable(false).show() else null
        lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { Updater.latest() }
                waiting?.dismiss()
                if (r != null && Updater.isNewer(r)) {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Mise à jour disponible")
                        .setMessage("${r.versionName} est disponible (vous avez la ${BuildConfig.VERSION_NAME}).\n\n${r.notes}".trim())
                        .setPositiveButton("Installer") { _, _ -> install(r) }
                        .setNegativeButton("Plus tard", null)
                        .show()
                } else if (manual) {
                    alert("Mise à jour", "RV Tube est à jour (version ${BuildConfig.VERSION_NAME}).")
                }
            } catch (e: Exception) {
                waiting?.dismiss()
                if (manual) alert("Mise à jour", "Impossible de vérifier : ${e.message}")
            }
        }
    }

    private fun install(r: Updater.Release) {
        // Android exige d'autoriser RV Tube à installer des applis (une seule fois)
        if (!packageManager.canRequestPackageInstalls()) {
            alert("Autorisation nécessaire",
                "Activez « Autoriser depuis cette source » pour RV Tube, revenez, puis appuyez de nouveau sur Installer.") {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                } catch (_: android.content.ActivityNotFoundException) {
                    // Certains téléviseurs n'ont pas cet écran : indiquer le chemin à la main
                    alert("Autorisation nécessaire",
                        "Ouvrez Paramètres > Sécurité et restrictions > Sources inconnues, et activez RV Tube.")
                }
            }
            return
        }
        val bar = LinearProgressIndicator(this).apply { max = 100; setPadding(48, 32, 48, 0) }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Téléchargement de ${r.versionName}…").setView(bar).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    Updater.downloadAndInstall(this@MainActivity, r) { p -> runOnUiThread { bar.progress = p } }
                }
                dlg.dismiss()
            } catch (e: Exception) {
                dlg.dismiss()
                alert("Mise à jour", "Échec : ${e.message}")
            }
        }
    }

    private fun alert(title: String, msg: String, onOk: (() -> Unit)? = null) {
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("OK") { _, _ -> onOk?.invoke() }.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Liens YouTube partagés ou ouverts depuis une autre appli. */
    private fun handleIntent(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        val url = Regex("""https?://\S*(youtube\.com|youtu\.be)\S*""").find(text)?.value
        if (url != null) openVideo(url) else { input.setText(text); search() }
    }

    private fun openVideo(url: String) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_URL, url))
    }

    private fun search() {
        val q = input.text.toString().trim()
        if (q.isEmpty()) return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        if (q.contains("youtube.com/") || q.contains("youtu.be/")) { openVideo(q); return }

        progress.visibility = View.VISIBLE
        message.visibility = View.GONE
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { Yt.search(q) }
                current = res
                adapter.set(res.items)
                list.scrollToPosition(0)
                if (res.items.isEmpty()) showMessage("Aucun résultat.")
            } catch (e: Exception) {
                showMessage("Erreur : ${e.message ?: e.javaClass.simpleName}")
            } finally {
                progress.visibility = View.GONE
            }
        }
    }

    private fun loadMore() {
        val cur = current ?: return
        if (loadingMore || cur.nextPage == null) return
        loadingMore = true
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { Yt.more(cur) }
                current = res
                adapter.add(res.items)
            } catch (_: Exception) {
            } finally {
                loadingMore = false
            }
        }
    }

    private fun showMessage(t: String) {
        message.text = t
        message.visibility = View.VISIBLE
    }

    @Deprecated("API Android")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        Destination.onResult(this, requestCode, resultCode, data)
    }

    /** Bouclier orange quand le VPN est actif. */
    private fun showVpnState() {
        val b = findViewById<ImageButton>(R.id.vpn_button)
        val attr = if (Vpn.active) androidx.appcompat.R.attr.colorPrimary else com.google.android.material.R.attr.colorOnSurface
        val tv = android.util.TypedValue()
        theme.resolveAttribute(attr, tv, true)
        b.imageTintList = android.content.res.ColorStateList.valueOf(tv.data)
        b.contentDescription = if (Vpn.active) "VPN activé" else "VPN désactivé"
    }
}
