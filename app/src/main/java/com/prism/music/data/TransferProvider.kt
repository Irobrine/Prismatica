package com.prism.music.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Base64
import android.util.Log
import com.prism.music.PrismApp
import com.prism.music.data.innertube.InnerTube
import kotlinx.coroutines.runBlocking

/**
 * Serves a phone's compatible data to the desktop over USB (`adb shell content read --uri
 * content://<applicationId>.transfer/...`), requiring USB debugging and an authorized ADB connection. Only the shell
 * user (or root, or Prism itself) may read it; another app can't.
 *
 * `manifest` answers [TransferManifest] (entries and fingerprints). `bundle` streams a Prism backup zip with the
 * backup manifest and only the entries asked for (`all=1` for the first transfer, or `names=<base64url>` for the
 * changed entries). The zip goes straight through a pipe, so nothing is written to storage first. Sign-ins and
 * phone-only models are never part of the transfer ([Backup.TRANSFER_PARTS]).
 */
class TransferProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        checkCaller()
        val app = context?.applicationContext as? PrismApp ?: error("Prism isn't running")
        val c = app.containerOrNull ?: error("Prism is still starting")
        val what = uri.pathSegments.firstOrNull() ?: error("no transfer resource")
        val names: Set<String>? = when {
            what == "manifest" -> null
            what == "bundle" && uri.getQueryParameter("all") == "1" -> null
            what == "bundle" -> decodeNames(uri.getQueryParameter("names"))
            else -> error("unknown transfer resource: $what")
        }
        val offset = uri.getQueryParameter("offset")?.toLongOrNull() ?: 0L
        if (what == "bundle" && offset > 0 && (names == null || names.size != 1)) {
            error("a resumed transfer needs exactly one entry")
        }
        val pipe = ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]
        val out = ParcelFileDescriptor.AutoCloseOutputStream(write)
        Thread({
            try {
                if (what == "manifest") {
                    val manifest = runBlocking { c.backup.transferManifest() }
                    out.write(InnerTube.json.encodeToString(TransferManifest.serializer(), manifest).toByteArray())
                    out.flush()
                } else {
                    runBlocking { c.backup.exportTransfer(out, names, offset) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "transfer failed: $t")
            } finally {
                runCatching { out.close() }
            }
        }, "prism-transfer").apply { isDaemon = true }.start()
        return read
    }

    private fun checkCaller() {
        val uid = Binder.getCallingUid()
        if (uid != Process.SHELL_UID && uid != Process.ROOT_UID && uid != Process.myUid()) {
            throw SecurityException("Prism transfer is only for adb")
        }
    }

    private fun decodeNames(param: String?): Set<String> {
        if (param.isNullOrEmpty()) return emptySet()
        val bytes = Base64.decode(param, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return String(bytes, Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toSet()
    }

    companion object {
        private const val TAG = "PrismTransfer"
        const val AUTHORITY_SUFFIX = ".transfer"
        const val MANIFEST_PATH = "manifest"
        const val BUNDLE_PATH = "bundle"

        /** The query value for a bundle of [names] (null: every entry). */
        fun namesParam(names: Collection<String>?): String? {
            if (names == null) return null
            val bytes = names.joinToString("\n").toByteArray(Charsets.UTF_8)
            return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }
    }
}
