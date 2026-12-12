package com.tubelibre.app

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration

/** Détection téléviseur (Android TV / Google TV / Fire TV). */
object Tv {
    fun isTv(ctx: Context): Boolean {
        val ui = ctx.getSystemService(UiModeManager::class.java)
        return ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature("android.software.leanback")
    }

    /** À la télécommande, l'élément sélectionné grossit un peu pour bien se voir de loin. */
    fun highlightOnFocus(vararg views: android.view.View) {
        for (v in views) v.setOnFocusChangeListener { view, has ->
            val s = if (has) 1.12f else 1f
            view.animate().scaleX(s).scaleY(s).setDuration(120).start()
        }
    }

    /** Marges de sécurité : certains téléviseurs rognent les bords de l'image (overscan). */
    fun applySafeMargins(a: Activity) {
        val d = a.resources.displayMetrics.density
        val content = a.findViewById<android.view.ViewGroup>(android.R.id.content)
        content.setPadding((48 * d).toInt(), (27 * d).toInt(), (48 * d).toInt(), (27 * d).toInt())
        // l'élément sélectionné (agrandi) peut déborder dans la marge sans être coupé
        content.clipToPadding = false
        content.clipChildren = false
    }
}
