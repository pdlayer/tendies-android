package com.pdlayer.tendies.caml

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

class TendiesRepository(private val context: Context) {

    companion object {
        const val ACTION_RELOAD = "com.pdlayer.tendies.ACTION_RELOAD"
        const val ACTION_CONFIG_CHANGED = "com.pdlayer.tendies.ACTION_CONFIG_CHANGED"
        const val ACTION_SYSUI_STATE = "com.pdlayer.tendies.ACTION_SYSUI_STATE"
        const val ACTION_SHADE_EXPANSION = "com.pdlayer.tendies.ACTION_SHADE_EXPANSION"
        private const val PREFS_NAME = "tendies_prefs"
        private const val KEY_ACTIVE_ID = "active_tendie_id"
        private const val KEY_DEPTH_ENABLED = "depth_enabled"
        private const val KEY_AOD_SYNC_ENABLED = "aod_sync_enabled"
        private const val KEY_COVER_SHEET_ENABLED = "cover_sheet_enabled"
        private const val KEY_ANIM_SPEED = "anim_speed"
    }

    private val rootStore = File(context.filesDir, "tendies").apply { mkdirs() }
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getTendiesRootDir(): File = rootStore

    fun getActiveId(): String? = prefs.getString(KEY_ACTIVE_ID, null)

    fun isDepthEnabled(): Boolean = prefs.getBoolean(KEY_DEPTH_ENABLED, true)

    fun setDepthEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEPTH_ENABLED, enabled).apply()
        notifyChanged()
    }

    fun isAodSyncEnabled(): Boolean = prefs.getBoolean(KEY_AOD_SYNC_ENABLED, true)

    fun setAodSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AOD_SYNC_ENABLED, enabled).apply()
        notifyChanged()
    }

    fun isCoverSheetEnabled(): Boolean = prefs.getBoolean(KEY_COVER_SHEET_ENABLED, true)

    fun setCoverSheetEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_COVER_SHEET_ENABLED, enabled).apply()
        notifyChanged()
    }

    fun getAnimSpeed(): Float = prefs.getFloat(KEY_ANIM_SPEED, 0.85f).coerceIn(0.25f, 1.50f)

    fun setAnimSpeed(speed: Float) {
        prefs.edit().putFloat(KEY_ANIM_SPEED, speed.coerceIn(0.25f, 1.50f)).apply()
        notifyChanged()
    }

    fun setActiveId(id: String) {
        prefs.edit().putString(KEY_ACTIVE_ID, id).apply()
        notifyChanged()
    }

    private fun notifyChanged() {
        context.sendBroadcast(Intent(ACTION_RELOAD).setPackage(context.packageName))
        context.sendBroadcast(Intent(ACTION_CONFIG_CHANGED))
    }

    fun getActivePackage(): TendiesPackage? {
        val all = listPackages()
        val active = getActiveId()
        return all.firstOrNull { it.id == active } ?: all.firstOrNull()
    }

    fun listPackages(): List<TendiesPackage> {
        val dirs = rootStore.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }
            ?: return emptyList()
        return dirs.mapNotNull { loadPackage(it) }
    }

    fun deletePackage(id: String) {
        File(rootStore, id).deleteRecursively()
        if (getActiveId() == id) {
            val next = listPackages().firstOrNull()
            prefs.edit().putString(KEY_ACTIVE_ID, next?.id).apply()
            notifyChanged()
        }
    }

    fun importFromUri(uri: Uri): TendiesPackage? {
        val displayName = queryDisplayName(uri)
            ?.removeSuffix(".tendies")
            ?.removeSuffix(".zip")
            ?.ifBlank { "Tendie" }
            ?: "Tendie_${System.currentTimeMillis() % 10000}"

        val slug = displayName.lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_')
            .ifBlank { "tendie" } + "_" + (System.currentTimeMillis() % 100000)

        val targetDir = File(rootStore, slug).apply { mkdirs() }
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                unzipSafely(stream, targetDir)
            } ?: run {
                targetDir.deleteRecursively()
                return null
            }

            val meta = JSONObject().put("displayName", displayName)
            File(targetDir, "meta.json").writeText(meta.toString())

            val pkg = loadPackage(targetDir)
            if (pkg == null || pkg.documents.isEmpty()) {
                targetDir.deleteRecursively()
                null
            } else {
                setActiveId(pkg.id)
                pkg
            }
        } catch (e: Exception) {
            targetDir.deleteRecursively()
            throw e
        }
    }

    private fun loadPackage(dir: File): TendiesPackage? {
        val caDirs = findCaDirectories(dir)
        if (caDirs.isEmpty()) return null

        val docs = caDirs.mapNotNull { caDir ->
            val role = detectRole(caDir.name)
            CamlParser.parseDocument(caDir, role)
        }.sortedBy { roleOrder(it.role) }

        if (docs.isEmpty()) return null

        val metaFile = File(dir, "meta.json")
        val displayName = if (metaFile.exists()) {
            runCatching { JSONObject(metaFile.readText()).optString("displayName") }.getOrNull()
                ?.ifBlank { null } ?: dir.name
        } else dir.name

        val thumb = findThumbnail(docs)
        return TendiesPackage(
            id = dir.name,
            displayName = displayName,
            rootDir = dir,
            documents = docs,
            thumbnailPath = thumb
        )
    }

    private fun findCaDirectories(root: File): List<File> {
        val result = mutableListOf<File>()
        root.walkTopDown().forEach { f ->
            if (f.isDirectory &&
                !f.path.contains("__MACOSX") &&
                !f.name.startsWith("._") &&
                f.name.endsWith(".ca", ignoreCase = true) &&
                File(f, "main.caml").exists()
            ) {
                result.add(f)
            }
        }
        return result
    }

    private fun detectRole(caName: String): String {
        val lower = caName.lowercase()
        return when {
            "background" in lower -> "Background"
            "floating" in lower -> "Floating"
            "foreground" in lower -> "Foreground"
            else -> "Layer"
        }
    }

    private fun roleOrder(role: String): Int = when (role) {
        "Background" -> 0
        "Floating" -> 1
        "Layer" -> 2
        "Foreground" -> 3
        else -> 4
    }

    private fun findThumbnail(docs: List<CaDocument>): File? {
        for (doc in docs.sortedByDescending { if (it.role == "Floating") 1 else 0 }) {
            val assetsDir = File(doc.caDir, "assets")
            val files = assetsDir.listFiles()?.filter {
                it.isFile && it.extension.lowercase() in setOf("png", "webp", "jpg", "jpeg")
            }?.sortedBy { it.name }
            if (!files.isNullOrEmpty()) return files.first()
        }
        return null
    }

    private fun unzipSafely(input: InputStream, destDir: File) {
        val canonicalDest = destDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            val buf = ByteArray(16 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                val baseName = name.substringAfterLast('/')
                if (!name.contains("__MACOSX") && baseName != ".DS_Store" && !baseName.startsWith("._")) {
                    val outFile = File(destDir, name)
                    val canonicalOut = outFile.canonicalPath
                    if (!canonicalOut.startsWith(canonicalDest)) {
                        throw SecurityException("Zip Slip blocked: $name")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var read = zis.read(buf)
                            while (read != -1) {
                                fos.write(buf, 0, read)
                                read = zis.read(buf)
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
        }
        return uri.lastPathSegment
    }
}
