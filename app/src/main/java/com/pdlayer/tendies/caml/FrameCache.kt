package com.pdlayer.tendies.caml

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.LruCache
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

object SharedFrameCache {

    private const val MAX_TEXTURE_DIM = 2048

    private val budgetKb: Int = run {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        min(180 * 1024, (maxKb / 3).coerceAtLeast(32 * 1024))
    }

    private val cache = object : LruCache<String, Bitmap>(budgetKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private val decodePool = Executors.newFixedThreadPool(4) { r ->
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }.apply { isDaemon = true }
    }

    private val inFlight = Collections.synchronizedSet(mutableSetOf<String>())
    private val generation = AtomicInteger(0)
    private val loadedCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)
    @Volatile
    private var sequenceSampleSize = 1
    @Volatile
    private var lastPreloadSignature: String = ""

    fun getNonBlocking(file: File, isSequence: Boolean = false): Bitmap? {
        val key = file.absolutePath
        cache.get(key)?.let { return it }
        val ss = if (isSequence) sequenceSampleSize else 1
        enqueueDecode(file, sampleSize = ss, gen = generation.get(), countProgress = false)
        return null
    }

    fun prefetch(files: List<File>) {
        val gen = generation.get()
        val ss = sequenceSampleSize
        for (file in files) {
            enqueueDecode(file, sampleSize = ss, gen = gen, countProgress = false)
        }
    }

    fun preloadAll(staticFiles: List<File>, sequenceFiles: List<File>) {
        val sig = (staticFiles.firstOrNull()?.absolutePath ?: "") + "|" + (sequenceFiles.firstOrNull()?.absolutePath ?: "") + "|" + staticFiles.size + "|" + sequenceFiles.size
        if (sig != lastPreloadSignature) {
            lastPreloadSignature = sig
            cache.evictAll()
        }
        val gen = generation.incrementAndGet()
        inFlight.clear()
        loadedCount.set(0)
        totalCount.set(staticFiles.size + sequenceFiles.size)

        // Static cutouts (like 5444.png) always decode at full resolution first
        for (f in staticFiles) {
            if (cache.get(f.absolutePath) != null) {
                loadedCount.incrementAndGet()
            } else {
                enqueueDecode(f, sampleSize = 1, gen = gen, countProgress = true)
            }
        }

        if (sequenceFiles.isEmpty()) return

        // Estimate memory footprint of sequence from frame 0
        val first = sequenceFiles.first()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(first.absolutePath, bounds)
        val bpp = if (first.extension.equals("png", ignoreCase = true)) 4L else 2L
        val frameBytes = bounds.outWidth.toLong() * bounds.outHeight.toLong() * bpp
        val totalKb = (frameBytes * sequenceFiles.size) / 1024L
        val budget75 = (budgetKb * 3L) / 4L

        val ss = if (totalKb > budget75 * 4L && frameBytes > 0L) 2 else 1
        sequenceSampleSize = ss

        val fullFits = (totalKb / (ss * ss)) <= budget75
        val toPreload = if (fullFits) sequenceFiles else sequenceFiles.take(16)
        if (!fullFits) {
            totalCount.set(staticFiles.size + toPreload.size)
        }

        for (f in toPreload) {
            if (cache.get(f.absolutePath) != null) {
                loadedCount.incrementAndGet()
            } else {
                enqueueDecode(f, sampleSize = ss, gen = gen, countProgress = true)
            }
        }
    }

    fun getProgress(): Pair<Int, Int> = loadedCount.get() to totalCount.get()

    fun trimHalf() {
        cache.trimToSize(budgetKb / 2)
    }

    private fun enqueueDecode(file: File, sampleSize: Int, gen: Int, countProgress: Boolean) {
        val key = file.absolutePath
        if (cache.get(key) != null || !inFlight.add(key)) return
        decodePool.execute {
            try {
                if (gen != generation.get()) return@execute
                if (cache.get(key) == null && file.exists()) {
                    decodeBitmap(file, sampleSize)?.let { bmp ->
                        bmp.prepareToDraw()
                        cache.put(key, bmp)
                    }
                }
                if (countProgress && gen == generation.get()) {
                    loadedCount.incrementAndGet()
                }
            } finally {
                inFlight.remove(key)
            }
        }
    }

    private fun computeCapSampleSize(width: Int, height: Int): Int {
        var ss = 1
        while (width / ss > MAX_TEXTURE_DIM || height / ss > MAX_TEXTURE_DIM) {
            ss *= 2
        }
        return ss
    }

    private fun decodeBitmap(file: File, sampleSize: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val capSs = computeCapSampleSize(boundsOpts.outWidth, boundsOpts.outHeight)
        val effSampleSize = maxOf(sampleSize, capSs)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = effSampleSize
            inPreferredConfig = if (file.extension.equals("png", ignoreCase = true)) {
                Bitmap.Config.ARGB_8888
            } else {
                Bitmap.Config.RGB_565
            }
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }
}
