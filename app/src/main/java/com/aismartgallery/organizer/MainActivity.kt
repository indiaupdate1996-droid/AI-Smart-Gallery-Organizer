package com.aismartgallery.organizer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var totals: TextView
    private lateinit var current: TextView
    private lateinit var history: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var writePromptShownThisSession = false
    private val refreshTask = object : Runnable {
        override fun run() {
            refreshDashboard()
            handler.postDelayed(this, 3000)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasFullMediaPermission()) {
            startOrganizer()
        } else {
            Toast.makeText(
                this,
                "Please choose Allow all photos and videos. Selected-only access cannot scan the full gallery.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val writeRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            clearPendingAndRetry()
        } else {
            Toast.makeText(this, "Write permission was not granted.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
            setBackgroundColor(0xFF101010.toInt())
        }
        val heading = TextView(this).apply {
            text = "AI Smart Gallery Organizer"
            textSize = 25f
            setTextColor(0xFF6D91FF.toInt())
        }
        val intro = TextView(this).apply {
            text = "Photos • Videos • GIFs\nOn-device AI identifies media offline and renames the original file only when confidence is high. No media is uploaded or deleted. Background batches run automatically. Select Allow all photos and videos for full-gallery access."
            textSize = 15f
            setTextColor(0xFFE0E0E0.toInt())
            setPadding(0, 16, 0, 18)
        }
        status = makeText("Status: Not running", 15f)
        totals = makeText("Scanned: 0     Renamed: 0     Failed: 0", 16f)
        current = makeText("Currently scanning: None", 14f)
        val start = Button(this).apply {
            text = "ALLOW ACCESS & START SCANNING"
            setOnClickListener { requestMediaPermission() }
        }
        val scanNow = Button(this).apply {
            text = "SCAN A SMALL BATCH NOW"
            setOnClickListener { if (hasMediaPermission()) enqueueOneBatch() else requestMediaPermission() }
        }
        val stop = Button(this).apply {
            text = "PAUSE BACKGROUND SCANNING"
            setOnClickListener {
                WorkManager.getInstance(this@MainActivity).cancelUniqueWork(OrganizerWorker.PERIODIC_NAME)
                WorkManager.getInstance(this@MainActivity).cancelUniqueWork(OrganizerWorker.ONE_TIME_NAME)
                status.text = "Status: Paused. Background scanning is stopped."
                refreshDashboard()
            }
        }
        val clearHistoryBtn = Button(this).apply {
            text = "CLEAR HISTORY & COUNTERS"
            setOnClickListener {
                getSharedPreferences("gallery_organizer_state", Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
                writePromptShownThisSession = false
                status.text = "Status: History and counters cleared."
                refreshDashboard()
            }
        }
        val section = makeText("SCAN & RENAME HISTORY", 19f).apply {
            setTextColor(0xFF8EA9FF.toInt())
            setPadding(0, 22, 0, 10)
        }
        val historyScroll = ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).also { history = it.apply { orientation = LinearLayout.VERTICAL } })
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        root.addView(heading)
        root.addView(intro)
        root.addView(status)
        root.addView(totals)
        root.addView(current)
        root.addView(start)
        root.addView(scanNow)
        root.addView(stop)
        root.addView(clearHistoryBtn)
        root.addView(section)
        root.addView(historyScroll)
        setContentView(root)
        refreshDashboard()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTask)
        promptPendingWritePermission()
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTask)
        super.onPause()
    }

    private fun makeText(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(0xFFE5E5E5.toInt())
        setPadding(0, 7, 0, 7)
    }

    private fun refreshDashboard() {
        val data = GalleryHistory.snapshot(this)
        totals.text = "Scanned: ${data.optInt("scanned")}     Renamed: ${data.optInt("renamed")}     Failed: ${data.optInt("failed")}"
        val active = data.optString("current")
        current.text = if (active.isBlank()) "Currently scanning: None" else "Currently scanning: $active"
        val items = data.optJSONArray("history")
        history.removeAllViews()
        if (items == null || items.length() == 0) {
            history.addView(makeText("No scan history yet. Start a scan to see each file here.", 14f))
            return
        }
        for (i in items.length() - 1 downTo 0) {
            val item = items.optJSONObject(i) ?: JSONObject()
            val statusText = item.optString("status")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(12, 10, 12, 10)
                setBackgroundColor(0xFF202020.toInt())
            }
            val state = TextView(this).apply {
                text = when (statusText) {
                    "RENAMED" -> "✓ RENAMED"
                    "SKIPPED" -> "– SKIPPED"
                    else -> "! FAILED"
                }
                textSize = 13f
                setTextColor(
                    when (statusText) {
                        "RENAMED" -> 0xFF69D39A.toInt()
                        "SKIPPED" -> 0xFFB0B0B0.toInt()
                        else -> 0xFFFF8585.toInt()
                    }
                )
            }
            val old = makeText("Old: ${item.optString("oldName")}", 14f)
            row.addView(state)
            row.addView(old)
            if (statusText == "RENAMED") row.addView(makeText("New: ${item.optString("newName")}", 14f))
            val detail = item.optString("detail")
            if (detail.isNotBlank()) row.addView(makeText("Reason: $detail", 12f))
            val time = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(item.optLong("time")))
            row.addView(makeText(time, 11f))
            val params = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 }
            history.addView(row, params)
        }
    }

    private fun requestedPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 34) {
        arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
    } else if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasFullMediaPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasMediaPermission(): Boolean = hasFullMediaPermission()

    private fun requestMediaPermission() = permissionLauncher.launch(requestedPermissions())

    private fun promptPendingWritePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || writePromptShownThisSession) return
        val prefs = getSharedPreferences("gallery_organizer_state", Context.MODE_PRIVATE)
        val raw = prefs.getStringSet(OrganizerWorker.PENDING_WRITE_URIS, emptySet()).orEmpty()
        val uris = raw.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }.distinct().take(10)
        if (uris.isEmpty()) return
        writePromptShownThisSession = true
        try {
            val pendingIntent = MediaStore.createWriteRequest(contentResolver, uris)
            writeRequestLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
        } catch (_: Exception) {
            prefs.edit().remove(OrganizerWorker.PENDING_WRITE_URIS).apply()
        }
    }

    private fun clearPendingAndRetry() {
        val prefs = getSharedPreferences("gallery_organizer_state", Context.MODE_PRIVATE)
        prefs.edit().remove(OrganizerWorker.PENDING_WRITE_URIS).apply()
        writePromptShownThisSession = false
        val request = OneTimeWorkRequestBuilder<OrganizerWorker>().build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            OrganizerWorker.ONE_TIME_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
        status.text = "Status: Retrying pending items after permission grant."
    }

    private fun startOrganizer() {
        val request = PeriodicWorkRequestBuilder<OrganizerWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            OrganizerWorker.PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
        enqueueOneBatch()
        status.text = "Status: Running. Android may delay background batches to save battery."
        Toast.makeText(this, "Gallery organizer started", Toast.LENGTH_SHORT).show()
    }

    private fun enqueueOneBatch() {
        val request = OneTimeWorkRequestBuilder<OrganizerWorker>().build()
        WorkManager.getInstance(this).enqueueUniqueWork(
            OrganizerWorker.ONE_TIME_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
        status.text = "Status: A batch has been queued. History updates when each file finishes."
    }
}
