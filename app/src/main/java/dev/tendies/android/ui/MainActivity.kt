package dev.tendies.android.ui

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import dev.tendies.android.R
import dev.tendies.android.caml.PosterState
import dev.tendies.android.caml.TendiesPackage
import dev.tendies.android.caml.TendiesRepository
import dev.tendies.android.databinding.ActivityMainBinding
import dev.tendies.android.wallpaper.TendiesWallpaperService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: TendiesRepository
    private lateinit var adapter: TendieAdapter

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

        handleIncomingIntent(intent)
        refreshListAndPreview()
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
        val list = repo.listPackages()
        val active = repo.getActivePackage()
        adapter.submitList(list, active?.id)
        binding.previewView.setPackage(active)
        binding.tvStats.text = if (active != null) {
            val frames = active.documents.sumOf { doc ->
                fun countFrames(l: dev.tendies.android.caml.CaLayer): Int =
                    l.animations.sumOf { it.imageFrames.size } + l.sublayers.sumOf { countFrames(it) }
                countFrames(doc.rootLayer)
            }
            val states = active.documents.flatMap { it.states.keys }.distinct().size
            "${active.displayName} • ${frames}f • ${states} states"
        } else {
            "No .tendies imported"
        }
        val checked = binding.toggleState.checkedButtonId
        val st = when (checked) {
            R.id.btnStateSleep -> PosterState.SLEEP
            R.id.btnStateUnlock -> PosterState.UNLOCK
            else -> PosterState.LOCKED
        }
        binding.previewView.setPosterState(st, animate = false)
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
