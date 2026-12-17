package com.pdlayer.tendies.ui

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.pdlayer.tendies.R
import com.pdlayer.tendies.caml.PosterState
import com.pdlayer.tendies.caml.SharedFrameCache
import com.pdlayer.tendies.caml.TendiesPackage
import com.pdlayer.tendies.caml.TendiesRepository
import com.pdlayer.tendies.databinding.ActivityMainBinding
import com.pdlayer.tendies.wallpaper.TendiesWallpaperService
import com.pdlayer.tendies.xposed.XposedStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: TendiesRepository
    private lateinit var adapter: TendieAdapter
    private var activePackage: TendiesPackage? = null

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            importTendiesUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = TendiesRepository(this)
        adapter = TendieAdapter(
            onSelect = { pkg ->
                repo.setActiveId(pkg.id)
                refreshListAndPreview()
            },
            onLongPress = { pkg -> confirmDelete(pkg) }
        )

        binding.rvTendies.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvTendies.adapter = adapter

        binding.toggleState.check(R.id.btnStateLocked)
        binding.toggleState.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val st = when (checkedId) {
                R.id.btnStateSleep -> PosterState.SLEEP
                R.id.btnStateUnlock -> PosterState.UNLOCK
                else -> PosterState.LOCKED
            }
            binding.previewView.setPosterState(st, animate = true)
        }

        binding.btnImport.setOnClickListener {
            pickFileLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSetWallpaper.setOnClickListener {
            openLiveWallpaperPicker()
        }

        setupRootAndLspControls()

        handleIncomingIntent(intent)
        refreshListAndPreview()

        lifecycleScope.launch {
            while (isActive) {
                updateStatsText()
                delay(500L)
            }
        }
    }

    private fun setupRootAndLspControls() {
        binding.swDepthEffect.isChecked = repo.isDepthEnabled()
        binding.swAodSync.isChecked = repo.isAodSyncEnabled()
        binding.swCoverSheet.isChecked = repo.isCoverSheetEnabled()

        binding.swDepthEffect.setOnCheckedChangeListener { _, isChecked ->
            repo.setDepthEnabled(isChecked)
        }
        binding.swAodSync.setOnCheckedChangeListener { _, isChecked ->
            repo.setAodSyncEnabled(isChecked)
        }
        binding.swCoverSheet.setOnCheckedChangeListener { _, isChecked ->
            repo.setCoverSheetEnabled(isChecked)
        }

        val initialSpeed = repo.getAnimSpeed()
        binding.previewView.setAnimSpeed(initialSpeed)
        binding.tvAnimSpeed.text = String.format(Locale.US, "Speed: %.2f×", initialSpeed)
        binding.sbAnimSpeed.progress = ((initialSpeed - 0.25f) / 0.05f).roundToInt().coerceIn(0, 25)
        binding.sbAnimSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val speed = 0.25f + progress * 0.05f
                binding.tvAnimSpeed.text = String.format(Locale.US, "Speed: %.2f×", speed)
                binding.previewView.setAnimSpeed(speed)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val progress = seekBar?.progress ?: return
                val speed = 0.25f + progress * 0.05f
                repo.setAnimSpeed(speed)
            }
        })

        binding.btnRestartSysUi.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Restart SystemUI?")
                .setMessage("Applies LSPosed Depth Effect & AOD hooks immediately.")
                .setPositiveButton("Restart") { _, _ ->
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            runCatching {
                                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "killall com.android.systemui"))
                                p.waitFor() == 0
                            }.getOrDefault(false)
                        }
                        if (!ok) {
                            Toast.makeText(this@MainActivity, "Root shell failed", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        val lspActive = XposedStatus.isModuleActive()
        lifecycleScope.launch {
            val hasRoot = withContext(Dispatchers.IO) {
                runCatching {
                    val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                    p.waitFor() == 0
                }.getOrDefault(false)
            }
            binding.btnRestartSysUi.isEnabled = hasRoot
            val rootStr = if (hasRoot) "Root: ✓" else "Root: ✗"
            val lspStr = if (lspActive) "LSPosed: ✓ Active" else "LSPosed: Enable in Manager"
            binding.tvXposedStatus.text = "$rootStr • $lspStr"
        }
    }

    private fun updateStatsText() {
        val active = activePackage
        if (active == null) {
            binding.tvStats.text = "No .tendies imported"
            return
        }
        val (loaded, total) = SharedFrameCache.getProgress()
        val fps = binding.previewView.getFps()
        val gyro = if (active.documents.any { it.parallaxRules.isNotEmpty() }) " • Gyro" else ""
        binding.tvStats.text = if (total > 0 && loaded < total) {
            "${active.displayName} • Loading $loaded/$total$gyro"
        } else {
            "${active.displayName} • ${fps} FPS$gyro"
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { importTendiesUri(it) }
        }
    }

    private fun importTendiesUri(uri: Uri) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { repo.importFromUri(uri) }
            }
            binding.progressBar.visibility = View.GONE
            res.onSuccess { pkg ->
                if (pkg != null) {
                    Toast.makeText(this@MainActivity, "Imported: ${pkg.displayName}", Toast.LENGTH_SHORT).show()
                    refreshListAndPreview()
                } else {
                    Toast.makeText(this@MainActivity, "No .ca wallpaper layers found in file", Toast.LENGTH_LONG).show()
                }
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Import failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshListAndPreview() {
        lifecycleScope.launch {
            val (list, active) = withContext(Dispatchers.IO) {
                repo.listPackages() to repo.getActivePackage()
            }
            activePackage = active
            adapter.submitList(list, active?.id)
            binding.previewView.setPackage(active)
            updateStatsText()
            val checked = binding.toggleState.checkedButtonId
            val st = when (checked) {
                R.id.btnStateSleep -> PosterState.SLEEP
                R.id.btnStateUnlock -> PosterState.UNLOCK
                else -> PosterState.LOCKED
            }
            binding.previewView.setPosterState(st, animate = false)
        }
    }

    private fun confirmDelete(pkg: TendiesPackage) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${pkg.displayName}?")
            .setPositiveButton("Delete") { _, _ ->
                repo.deletePackage(pkg.id)
                refreshListAndPreview()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openLiveWallpaperPicker() {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(this@MainActivity, TendiesWallpaperService::class.java)
            )
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            }.onFailure {
                Toast.makeText(this, "Live Wallpaper picker unavailable", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
