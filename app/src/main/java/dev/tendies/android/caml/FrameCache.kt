package dev.tendies.android.caml

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

class FrameCache(maxKb: Int = 24 * 1024) {

    private val cache = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private val prefetchExecutor = Executors.newSingleThreadExecutor()
    private val inFlight = Collections.synchronizedSet(mutableSetOf<String>())

    fun getOrDecode(file: File, allowPrefetch: Boolean = true): Bitmap? {
        val key = file.absolutePath
        cache.get(key)?.let { return it }

        val bmp = decodeBitmap(file) ?: return null
        cache.put(key, bmp)
        return bmp
    }

    fun prefetch(files: List<File>) {
        for (file in files) {
            val key = file.absolutePath
            if (cache.get(key) != null || !inFlight.add(key)) continue
            prefetchExecutor.execute {
                try {
                    if (cache.get(key) == null && file.exists()) {
                        decodeBitmap(file)?.let { cache.put(key, it) }
                    }
                } finally {
                    inFlight.remove(key)
                }
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }

    fun shutdown() {
        prefetchExecutor.shutdownNow()
        cache.evictAll()
    }

    private fun decodeBitmap(file: File): Bitmap? {
        if (!file.exists()) return null
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = if (file.extension.equals("png", ignoreCase = true)) {
                Bitmap.Config.ARGB_8888
            } else {
                Bitmap.Config.RGB_565
            }
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }
}
