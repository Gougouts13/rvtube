package com.tubelibre.app

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * VPN de RV Tube : tout le trafic de l'appli (recherche, lecture, téléchargements, miniatures, cast)
 * passe par un proxy SOCKS5, par exemple celui de PIA (Private Internet Access).
 * Les noms de domaine sont résolus par le VPN (pas de fuite DNS).
 */
object Vpn {
    const val DEFAULT_HOST = "proxy-nl.privateinternetaccess.com"
    const val DEFAULT_PORT = 1080

    class Settings(val on: Boolean, val host: String, val port: Int, val user: String, val pass: String)

    private fun prefs(c: Context) = c.getSharedPreferences("vpn", Context.MODE_PRIVATE)

    fun load(c: Context): Settings = prefs(c).let {
        Settings(
            it.getBoolean("on", false), it.getString("host", DEFAULT_HOST) ?: DEFAULT_HOST,
            it.getInt("port", DEFAULT_PORT), it.getString("user", "") ?: "", it.getString("pass", "") ?: ""
        )
    }

    private fun save(c: Context, s: Settings) {
        prefs(c).edit().putBoolean("on", s.on).putString("host", s.host).putInt("port", s.port)
            .putString("user", s.user).putString("pass", s.pass).apply()
        apply(s)
    }

    @Volatile var active = false
        private set

    fun init(c: Context) = apply(load(c))

    private fun apply(s: Settings) {
        active = s.on && s.host.isNotBlank()
        OkDownloader.rebuild(if (active) s else null)
    }

    /** Fait passer un client OkHttp par le proxy SOCKS5. */
    fun configure(b: OkHttpClient.Builder, s: Settings) {
        b.socketFactory(Socks5SocketFactory(s.host.trim(), s.port, s.user, s.pass))
        b.dns(RemoteDns)
    }

    private fun isLiteral(host: String) =
        host.contains(':') || host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))

    /**
     * Pas de résolution locale : chaque nom reçoit une fausse adresse unique (240.x.x.x) qui garde
     * le nom ; le proxy SOCKS5 reçoit le nom et fait lui-même la résolution.
     */
    private object RemoteDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (isLiteral(hostname)) return InetAddress.getAllByName(hostname).toList()
            val h = hostname.hashCode()
            val fake = byteArrayOf(
                (240 or ((h ushr 24) and 0x0f)).toByte(), (h ushr 16).toByte(), (h ushr 8).toByte(), h.toByte()
            )
            return listOf(InetAddress.getByAddress(hostname, fake))
        }
    }

    private class Socks5SocketFactory(
        val host: String, val port: Int, val user: String, val pass: String,
    ) : SocketFactory() {
        override fun createSocket(): Socket = Socks5Socket(host, port, user, pass)
        override fun createSocket(h: String, p: Int): Socket =
            createSocket().apply { connect(InetSocketAddress.createUnresolved(h, p)) }
        override fun createSocket(h: String, p: Int, la: InetAddress?, lp: Int): Socket = createSocket(h, p)
        override fun createSocket(a: InetAddress, p: Int): Socket =
            createSocket().apply { connect(InetSocketAddress(a, p)) }
        override fun createSocket(a: InetAddress, p: Int, la: InetAddress?, lp: Int): Socket = createSocket(a, p)
    }

    /** Socket qui ouvre la connexion à travers un proxy SOCKS5 (RFC 1928 / 1929). */
    private class Socks5Socket(
        val proxyHost: String, val proxyPort: Int, val user: String, val pass: String,
    ) : Socket() {

        override fun connect(endpoint: SocketAddress?) = connect(endpoint, 0)

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: throw IOException("Adresse invalide")
            try {
                super.connect(InetSocketAddress(proxyHost, proxyPort), timeout)
            } catch (e: IOException) {
                throw IOException("VPN injoignable ($proxyHost:$proxyPort) : ${e.message}", e)
            }
            val old = soTimeout
            soTimeout = if (timeout > 0) timeout else 15_000
            try {
                handshake(target)
            } catch (e: IOException) {
                close(); throw e
            }
            soTimeout = old
        }

        private fun handshake(t: InetSocketAddress) {
            val o = getOutputStream()
            val i = DataInputStream(getInputStream())
            val auth = user.isNotEmpty()
            o.write(if (auth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0)); o.flush()
            if (i.readUnsignedByte() != 5) throw IOException("Le serveur VPN n'est pas un proxy SOCKS5")
            when (i.readUnsignedByte()) {
                0 -> {}
                2 -> {
                    val u = user.toByteArray(); val p = pass.toByteArray()
                    val b = ByteArrayOutputStream()
                    b.write(1); b.write(u.size); b.write(u); b.write(p.size); b.write(p)
                    o.write(b.toByteArray()); o.flush()
                    i.readUnsignedByte()
                    if (i.readUnsignedByte() != 0) throw IOException("VPN : identifiant ou mot de passe SOCKS refusé")
                }
                else -> throw IOException(
                    if (auth) "VPN : authentification refusée" else "VPN : il faut un identifiant et un mot de passe"
                )
            }
            val req = ByteArrayOutputStream()
            req.write(byteArrayOf(5, 1, 0))
            val host = t.hostString
            val literal = t.address?.takeIf { isLiteral(host) }
            if (literal != null) {
                req.write(if (literal is Inet6Address) 4 else 1); req.write(literal.address)
            } else {
                val hb = host.toByteArray(); req.write(3); req.write(hb.size); req.write(hb)
            }
            req.write(t.port shr 8); req.write(t.port and 0xff)
            o.write(req.toByteArray()); o.flush()
            i.readUnsignedByte()
            val rep = i.readUnsignedByte()
            i.readUnsignedByte()
            val skip = when (i.readUnsignedByte()) {
                1 -> 4; 4 -> 16; 3 -> i.readUnsignedByte()
                else -> throw IOException("VPN : réponse invalide du proxy")
            }
            i.readFully(ByteArray(skip + 2))
            if (rep != 0) throw IOException("VPN : connexion refusée par le proxy (code $rep)")
        }
    }

    // ----- Écran de réglage -----

    fun showDialog(a: Activity, onChange: () -> Unit) {
        val s = load(a)
        val d = a.resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val sw = SwitchCompat(a).apply { text = "Passer par le VPN"; isChecked = s.on; textSize = 17f }
        fun field(hint: String, value: String, type: Int) = EditText(a).apply {
            isSingleLine = true          // avant inputType, sinon le mot de passe reste visible
            this.hint = hint; inputType = type; setText(value)
            if (type and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0)
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        }
        val host = field("Serveur", s.host, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val port = field("Port", s.port.toString(), InputType.TYPE_CLASS_NUMBER)
        val user = field("Identifiant SOCKS (commence par x)", s.user, InputType.TYPE_CLASS_TEXT)
        val pass = field("Mot de passe SOCKS", s.pass,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val help = TextView(a).apply {
            textSize = 13f
            text = "PIA : sur le site privateinternetaccess.com, connectez-vous, puis « Generate SOCKS " +
                "Password » (dans le compte, rubrique des identifiants). Ce ne sont PAS l'identifiant et " +
                "le mot de passe habituels de PIA."
        }
        val status = TextView(a).apply { textSize = 14f; setPadding(0, pad / 2, 0, 0) }
        listOf<View>(sw, host, port, user, pass, help, status).forEach { box.addView(it) }

        fun current() = Settings(sw.isChecked, host.text.toString().trim(),
            port.text.toString().toIntOrNull() ?: DEFAULT_PORT, user.text.toString().trim(), pass.text.toString())

        val dlg = MaterialAlertDialogBuilder(a)
            .setTitle("VPN (PIA)")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                save(a, current())
                Toast.makeText(a, if (active) "VPN activé" else "VPN désactivé", Toast.LENGTH_SHORT).show()
                onChange()
            }
            .setNeutralButton("Tester", null)
            .setNegativeButton("Annuler", null)
            .show()
        dlg.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            val t = current()
            status.text = "Test en cours…"
            thread {
                val msg = try {
                    "Adresse vue par YouTube : " + whoAmI(t)
                } catch (e: Exception) {
                    "Échec : " + (e.message ?: e.javaClass.simpleName)
                }
                a.runOnUiThread { status.text = msg }
            }
        }
    }

    /** Adresse internet et pays vus de l'extérieur, avec ou sans VPN. */
    private fun whoAmI(s: Settings): String {
        val b = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        if (s.on) configure(b, s)
        b.build().newCall(Request.Builder().url("https://ipinfo.io/json").build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val j = JSONObject(r.body?.string() ?: "{}")
            val where = listOf(j.optString("city"), j.optString("country")).filter { it.isNotEmpty() }.joinToString(", ")
            return j.optString("ip") + (if (where.isNotEmpty()) " ($where)" else "") +
                (if (s.on) "" else "\n(VPN coupé : c'est votre adresse réelle)")
        }
    }
}
