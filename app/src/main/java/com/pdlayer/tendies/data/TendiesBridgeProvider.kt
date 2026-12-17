package com.pdlayer.tendies.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import com.pdlayer.tendies.caml.TendiesRepository
import org.json.JSONArray
import java.io.File
import java.io.FileNotFoundException

/**
 * Exposes active .tendies metadata, main.caml files, and transparent cutout .png assets
 * to com.android.systemui for the LSPosed Depth Effect overlay without world-readable files.
 */
class TendiesBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun enforceCallerAllowed() {
        val pkg = callingPackage
        if (pkg == "com.android.systemui" || pkg == "com.pdlayer.tendies") return
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == 0 || uid == Process.SYSTEM_UID) return
        val ctx = context ?: throw SecurityException("No context")
        val pkgs = ctx.packageManager.getPackagesForUid(uid)
        if (pkgs?.contains("com.android.systemui") == true) return
        throw SecurityException("Caller uid=$uid pkg=$pkg is not authorized")
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceCallerAllowed()
        if (method != "get_state") return Bundle()

        val ctx = context ?: return Bundle()
        val repo = TendiesRepository(ctx)
        val activeId = repo.getActiveId()
            ?: repo.listPackages().firstOrNull()?.id
            ?: ""

        val filesArray = JSONArray()
        if (activeId.isNotEmpty()) {
            val activeDir = File(repo.getTendiesRootDir(), activeId)
            if (activeDir.isDirectory) {
                activeDir.walkTopDown().forEach { f ->
                    if (f.isFile && !f.path.contains("__MACOSX") && !f.name.startsWith("._")) {
                        val lower = f.name.lowercase()
                        if (lower == "main.caml" ||
                            lower.endsWith(".png") ||
                            lower.endsWith(".jpg") ||
                            lower.endsWith(".jpeg") ||
                            lower.endsWith(".webp")
                        ) {
                            val rel = f.relativeTo(activeDir).path.replace(File.separatorChar, '/')
                            filesArray.put(rel)
                        }
                    }
                }
            }
        }

        return Bundle().apply {
            putString("activeId", activeId)
            putBoolean("depthEnabled", repo.isDepthEnabled())
            putBoolean("aodSyncEnabled", repo.isAodSyncEnabled())
            putBoolean("coverSheetEnabled", repo.isCoverSheetEnabled())
            putFloat("animSpeed", repo.getAnimSpeed())
            putString("filesJson", filesArray.toString())
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        enforceCallerAllowed()
        if (mode != "r") throw SecurityException("Read-only provider")
        val ctx = context ?: throw FileNotFoundException("No context")
        val segments = uri.pathSegments
        // Expected: /file/<activeId>/<relPath...>
        if (segments.size < 3 || segments[0] != "file") {
            throw FileNotFoundException("Invalid URI: $uri")
        }
        val activeId = segments[1]
        val relPath = segments.drop(2).joinToString(File.separator)
        val rootDir = TendiesRepository(ctx).getTendiesRootDir().canonicalFile
        val target = File(File(rootDir, activeId), relPath).canonicalFile
        val rootPrefix = rootDir.path + File.separator
        if (!target.path.startsWith(rootPrefix) || !target.isFile) {
            throw FileNotFoundException("File not found: $uri")
        }
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
