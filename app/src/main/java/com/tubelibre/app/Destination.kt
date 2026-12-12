package com.tubelibre.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException

/**
 * Où ranger les téléchargements :
 *  - "default"     : Téléchargements/RV Tube dans la mémoire interne
 *  - "tree:<uri>"  : dossier choisi avec le sélecteur Android (clé USB, carte SD, autre dossier)
 *  - "file:<chemin>" : dossier de RV Tube sur une clé USB / carte SD (si le sélecteur n'existe pas sur la télé)
 */
object Destination {
    private const val PREFS = "rvtube"
    private const val KEY = "dest"
    private const val KEY_NAME = "destName"
    const val REQ_TREE = 41
    const val SUBDIR = "RV Tube"

    fun current(ctx: Context): String = prefs(ctx).getString(KEY, "default") ?: "default"

    fun label(ctx: Context): String =
        if (current(ctx) == "default") "Mémoire interne › Téléchargements/RV Tube"
        else prefs(ctx).getString(KEY_NAME, null) ?: "Dossier choisi"

    fun isDefault(ctx: Context) = current(ctx) == "default"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun save(ctx: Context, value: String, name: String) {
        prefs(ctx).edit().putString(KEY, value).putString(KEY_NAME, name).apply()
    }

    fun resetToDefault(ctx: Context) = save(ctx, "default", "")

    /** Une destination proposée dans la liste. */
    class Choice(val label: String, val action: (Activity) -> Unit)

    /** Clés USB et cartes SD branchées (hors mémoire interne). */
    fun removableVolumes(ctx: Context): List<Pair<String, File>> {
        val sm = ctx.getSystemService(StorageManager::class.java)
        return ctx.getExternalFilesDirs(null).drop(1).filterNotNull().mapNotNull { appDir ->
            if (Environment.getExternalStorageState(appDir) != Environment.MEDIA_MOUNTED) return@mapNotNull null
            val name = sm?.getStorageVolume(appDir)?.getDescription(ctx) ?: "Clé USB / carte SD"
            name to appDir
        }
    }

    fun choices(ctx: Context): List<Choice> {
        val list = mutableListOf<Choice>()
        list += Choice("Mémoire interne › Téléchargements/RV Tube") { a ->
            resetToDefault(a); toast(a, "Destination : mémoire interne")
        }
        for ((name, appDir) in removableVolumes(ctx)) {
            list += Choice("$name › dossier RV Tube") { a -> chooseVolume(a, name, appDir) }
        }
        if (canPickFolder(ctx)) {
            list += Choice("Autre dossier… (choisir)") { a -> pickFolder(a, null) }
        }
        return list
    }

    /** Fenêtre « Où enregistrer les téléchargements ? ». [after] est appelé une fois le choix fait. */
    fun showDialog(a: Activity, after: () -> Unit) {
        val choices = choices(a)
        val cur = label(a)
        val b = com.google.android.material.dialog.MaterialAlertDialogBuilder(a)
            .setTitle("Où enregistrer les téléchargements ?")
        if (choices.size == 1) {
            b.setMessage("Aucune clé USB ni carte SD détectée.\nBranchez-en une, puis revenez ici.\n\nActuellement : $cur")
                .setPositiveButton("OK") { _, _ -> after() }
        } else {
            val idx = choices.indexOfFirst { it.label.substringBefore(" › ") == cur.substringBefore(" › ") }
            b.setSingleChoiceItems(choices.map { it.label }.toTypedArray(), idx) { d, which ->
                d.dismiss()
                choices[which].action(a)
                if (!awaiting) after()
            }
        }
        b.setNegativeButton("Retour") { _, _ -> after() }.show()
    }

    private fun canPickFolder(ctx: Context) =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).resolveActivity(ctx.packageManager) != null

    /** Clé USB : on demande à Android l'accès à toute la clé ; sinon on écrit dans le dossier de RV Tube sur la clé. */
    @Suppress("DEPRECATION")
    private fun chooseVolume(a: Activity, name: String, appDir: File) {
        val vol = a.getSystemService(StorageManager::class.java)?.getStorageVolume(appDir)
        val intent: Intent? = when {
            vol == null -> null
            Build.VERSION.SDK_INT >= 29 -> vol.createOpenDocumentTreeIntent()
            else -> vol.createAccessIntent(null) // Android 7 à 9 : simple « Autoriser l'accès ? »
        }
        pendingName = name
        pendingFallback = appDir
        if (intent != null && intent.resolveActivity(a.packageManager) != null) {
            try { awaiting = true; a.startActivityForResult(intent, REQ_TREE); return }
            catch (_: ActivityNotFoundException) { awaiting = false } catch (_: SecurityException) { awaiting = false }
        }
        useAppDir(a, name, appDir)
    }

    private fun useAppDir(a: Activity, name: String, appDir: File) {
        val dir = File(appDir, SUBDIR).apply { mkdirs() }
        save(a, "file:${dir.path}", "$name › ${dir.path.substringAfter("/storage/").substringAfter('/')}")
        toast(a, "Destination : $name\n(dossier Android/data/com.tubelibre.app/files/RV Tube)")
    }

    /** Vrai pendant qu'une fenêtre Android d'autorisation / de choix de dossier est ouverte. */
    @Volatile var awaiting = false

    private var pendingName: String? = null
    private var pendingFallback: File? = null

    private fun pickFolder(a: Activity, initial: Uri?) {
        pendingName = null
        pendingFallback = null
        try {
            awaiting = true
            a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                if (initial != null && Build.VERSION.SDK_INT >= 26) putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
            }, REQ_TREE)
        } catch (_: ActivityNotFoundException) {
            awaiting = false
            toast(a, "Le choix d'un dossier n'est pas disponible sur cet appareil")
        }
    }

    /** À appeler depuis onActivityResult de l'activité. */
    fun onResult(a: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_TREE) return false
        awaiting = false
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            // Refus : pour une clé USB, on se rabat sur le dossier de RV Tube sur la clé
            val n = pendingName; val f = pendingFallback
            if (n != null && f != null) useAppDir(a, n, f)
            return true
        }
        try {
            a.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) { }
        val volName = pendingName
        val folder = treeLabel(uri)
        val name = if (volName != null) "$volName › ${if (folder.isEmpty()) "" else "$folder/"}$SUBDIR"
                   else "${folder.ifEmpty { "Dossier choisi" }}/$SUBDIR"
        save(a, "tree:$uri", name)
        toast(a, "Destination : $name")
        return true
    }

    private fun treeLabel(uri: Uri): String = try {
        DocumentsContract.getTreeDocumentId(uri).substringAfter(':', "")
    } catch (_: Exception) { "" }

    private fun toast(ctx: Context, s: String) =
        android.widget.Toast.makeText(ctx, s, android.widget.Toast.LENGTH_LONG).show()

    // ---------- Écriture (appelée par le service de téléchargement) ----------

    /** Copie [file] vers la destination choisie. Renvoie le nom de l'endroit, pour la notification. */
    fun write(ctx: Context, file: File, displayName: String, mime: String): String {
        val d = current(ctx)
        when {
            d.startsWith("tree:") -> writeTree(ctx, Uri.parse(d.removePrefix("tree:")), file, displayName, mime)
            d.startsWith("file:") -> writeDir(ctx, File(d.removePrefix("file:")), file, displayName, mime)
            else -> throw IllegalStateException("default")
        }
        return label(ctx)
    }

    private fun writeDir(ctx: Context, dir: File, file: File, displayName: String, mime: String) {
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Clé USB / carte SD introuvable")
        var dest = File(dir, displayName)
        var i = 2
        while (dest.exists()) { dest = File(dir, numbered(displayName, i)); i++ }
        file.copyTo(dest)
        MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), arrayOf(mime), null)
    }

    private fun writeTree(ctx: Context, tree: Uri, file: File, displayName: String, mime: String) {
        val cr = ctx.contentResolver
        val rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val sub = findChild(ctx, tree, rootDoc, SUBDIR)
            ?: DocumentsContract.createDocument(cr, rootDoc, DocumentsContract.Document.MIME_TYPE_DIR, SUBDIR)
            ?: throw IOException("Impossible de créer le dossier $SUBDIR")
        var name = displayName
        var i = 2
        while (findChild(ctx, tree, sub, name) != null) { name = numbered(displayName, i); i++ }
        val doc = DocumentsContract.createDocument(cr, sub, mime, name)
            ?: throw IOException("Impossible de créer le fichier")
        try {
            cr.openOutputStream(doc)!!.use { o -> file.inputStream().use { it.copyTo(o, 1 shl 20) } }
        } catch (e: Exception) {
            try { DocumentsContract.deleteDocument(cr, doc) } catch (_: Exception) { }
            throw e
        }
    }

    private fun findChild(ctx: Context, tree: Uri, parentDoc: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parentDoc))
        ctx.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        }
        return null
    }

    private fun numbered(displayName: String, i: Int): String {
        val dot = displayName.lastIndexOf('.')
        return if (dot > 0) "${displayName.substring(0, dot)} ($i)${displayName.substring(dot)}" else "$displayName ($i)"
    }
}
