package com.aismartgallery.organizer

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.TimeUnit

class NeedsUserWritePermissionException(val uri: Uri) : Exception("Write permission required")

class OrganizerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val PERIODIC_NAME = "gallery_organizer_periodic"
        const val ONE_TIME_NAME = "gallery_organizer_one_batch"
        private const val PREFS = "gallery_organizer_state"
        private const val PROCESSED = "processed_media_ids_v14"
        const val PENDING_WRITE_URIS = "pending_write_uris_v14"
        private const val BATCH_SIZE = 5
        // Conservative threshold: uncertain results are never used to rename files.
        private const val MIN_CONFIDENCE = 0.75f
    }

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val processed = prefs.getStringSet(PROCESSED, emptySet())?.toMutableSet() ?: mutableSetOf()
        val candidates = queryMedia()
        var completed = 0
        for (item in candidates) {
            if (completed >= BATCH_SIZE) break
            val key = "${item.id}:${item.isVideo}"
            if (processed.contains(key)) continue
            GalleryHistory.setCurrent(applicationContext, item.displayName)
            var bitmap: Bitmap? = null
            try {
                bitmap = makePreview(item.uri, item.isVideo)
                if (bitmap == null) {
                    GalleryHistory.add(
                        applicationContext,
                        item.displayName,
                        "",
                        "FAILED",
                        "Preview could not be created; original filename kept"
                    )
                    processed.add(key)
                    completed++
                    continue
                }

                val description = identifyOnDevice(bitmap)
                if (description == null) {
                    GalleryHistory.add(
                        applicationContext,
                        item.displayName,
                        "",
                        "FAILED",
                        "AI confidence was too low; original filename kept"
                    )
                    processed.add(key)
                    completed++
                    continue
                }

                val newName = safeFileName(description, item.extension, item.id)
                if (newName.equals(item.displayName, ignoreCase = true)) {
                    GalleryHistory.add(
                        applicationContext,
                        item.displayName,
                        item.displayName,
                        "SKIPPED",
                        "The filename already describes this media"
                    )
                } else {
                    renameOriginal(item.uri, newName)
                    GalleryHistory.add(
                        applicationContext,
                        item.displayName,
                        newName,
                        "RENAMED",
                        "Identified on-device; confidence threshold passed"
                    )
                }
                processed.add(key)
                completed++
            } catch (e: NeedsUserWritePermissionException) {
                val pending = prefs.getStringSet(PENDING_WRITE_URIS, emptySet())?.toMutableSet() ?: mutableSetOf()
                pending.add(e.uri.toString())
                prefs.edit().putStringSet(PENDING_WRITE_URIS, pending).apply()
                GalleryHistory.add(
                    applicationContext,
                    item.displayName,
                    "",
                    "FAILED",
                    "Needs Android write permission; queued for approval"
                )
                completed++
            } catch (e: Exception) {
                GalleryHistory.add(
                    applicationContext,
                    item.displayName,
                    "",
                    "FAILED",
                    e.message ?: "On-device identification or rename failed"
                )
                // Record every attempted item so one inaccessible file cannot block the queue.
                // A future "Retry failed" action can explicitly clear these IDs.
                processed.add(key)
                completed++
            } finally {
                bitmap?.recycle()
            }
        }
        prefs.edit().putStringSet(PROCESSED, processed).apply()
        Result.success()
    }

    private data class MediaItem(
        val id: Long,
        val uri: Uri,
        val isVideo: Boolean,
        val mimeType: String,
        val extension: String,
        val displayName: String
    )

    private fun queryMedia(): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        val resolver = applicationContext.contentResolver
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to false,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to true
        )
        for ((collection, isVideo) in collections) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DISPLAY_NAME
            )
            resolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val mime = cursor.getString(mimeCol) ?: "application/octet-stream"
                    val name = cursor.getString(nameCol) ?: "media"
                    val ext = name.substringAfterLast('.', if (isVideo) "mp4" else "jpg").lowercase(Locale.US)
                    result.add(MediaItem(id, ContentUris.withAppendedId(collection, id), isVideo, mime, ext, name))
                }
            }
        }
        return result
    }

    private fun makePreview(uri: Uri, isVideo: Boolean): Bitmap? {
        val resolver = applicationContext.contentResolver
        return if (isVideo) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(applicationContext, uri)
                retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } finally {
                retriever.release()
            }
        } else {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }
    }

    /**
     * Combines bundled offline OCR (Latin + Devanagari) with image labels.
     * Strong currency evidence is preferred over generic visual labels.
     * Returns null rather than guessing when evidence is weak.
     */
    private fun identifyOnDevice(bitmap: Bitmap): String? {
        val image = InputImage.fromBitmap(bitmap, 0)
        val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val devanagari = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        val ocrText = try {
            val latinResult = Tasks.await(latin.process(image), 30, TimeUnit.SECONDS).text
            val devanagariResult = Tasks.await(devanagari.process(image), 30, TimeUnit.SECONDS).text
            "$latinResult $devanagariResult"
        } finally {
            latin.close()
            devanagari.close()
        }

        val currencyName = detectIndianCurrency(ocrText)
        if (currencyName != null) return currencyName

        val labeler = ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
        return try {
            val labels = Tasks.await(labeler.process(image), 30, TimeUnit.SECONDS)
            val best = labels.maxByOrNull { it.confidence } ?: return null
            if (best.confidence < MIN_CONFIDENCE) return null
            best.text
        } finally {
            labeler.close()
        }
    }

    /**
     * Accept denomination only when OCR also finds a bank/currency clue.
     * This avoids renaming an unrelated photo merely because it contains a number.
     */
    private fun detectIndianCurrency(rawText: String): String? {
        val normalized = rawText.lowercase(Locale.ROOT)
            .replace(" ", "")
            .replace("\n", "")
            .replace(",", "")
            .replace(".", "")
        val hasBankOrCurrencyClue = listOf(
            "reservebankofindia", "rbi", "₹", "rs", "rupee", "rupees",
            "रुपये", "रुपया", "रूपये", "रूपया", "भारतीय"
        ).any { normalized.contains(it) }

        if (!hasBankOrCurrencyClue) return null

        val denominations = listOf(
            "2000" to "two_thousand",
            "500" to "five_hundred",
            "200" to "two_hundred",
            "100" to "one_hundred",
            "50" to "fifty",
            "20" to "twenty",
            "10" to "ten"
        )
        for ((digits, name) in denominations) {
            val devanagariDigits = digits.map { ch -> "०१२३४५६७८९"[ch.digitToInt()] }.joinToString("")
            if (normalized.contains(digits) || normalized.contains(devanagariDigits)) {
                return "indian_${name}_rupee_notes"
            }
        }
        return null
    }

    private fun safeFileName(description: String, extension: String, id: Long): String {
        val clean = description.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(55)
            .ifBlank { return "organized_media_$id.$extension" }
        return "${clean}_$id.$extension"
    }

    private fun renameOriginal(uri: Uri, newName: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
        }
        try {
            val updated = applicationContext.contentResolver.update(uri, values, null, null)
            check(updated > 0) { "Android did not allow renaming this media item; grant system rename permission if prompted" }
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                throw NeedsUserWritePermissionException(uri)
            }
            throw e
        }
    }
}
```[cite: 6]

---

### 2. `MainActivity.kt` (पूरा कोड)

```kotlin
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
            text = "Photos • Videos • GIFs\nOn-device AI identifies media offline and renames the original file only when confidence is high. No media is uploaded or deleted. Each batch processes up to 5 files. Select Allow all photos and videos for full-gallery access."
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
        val uris = raw.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }.take(20)
        if (uris.isEmpty()) return
        writePromptShownThisSession = true
        val pendingIntent = MediaStore.createWriteRequest(contentResolver, uris)
        writeRequestLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
    }

    private fun clearPendingAndRetry() {
        val prefs = getSharedPreferences("gallery_organizer_state", Context.MODE_PRIVATE)
        prefs.edit().remove(OrganizerWorker.PENDING_WRITE_URIS).remove("processed_media_ids_v14").apply()
        writePromptShownThisSession = false
        enqueueOneBatch()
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
```[cite: 5]

### कमिट करने के बाद एक तेज़ जाँच
* **GitHub Actions** में बिल्ड ग्रीन आए (यदि `compileSdk` 30 या उससे ऊपर है तो `MediaStore.createWriteRequest` बिना दिक्कत कम्पाइल होगा)[cite: 3, 5, 6]।
* फ़ोन पर नया APK इंस्टॉल करें, **SCAN A SMALL BATCH NOW** दबाएं, और पहली बार `Needs Android write permission` आने पर ऐप खोलते ही सिस्टम पॉपअप दिखना चाहिए[cite: 1, 5, 6]।
