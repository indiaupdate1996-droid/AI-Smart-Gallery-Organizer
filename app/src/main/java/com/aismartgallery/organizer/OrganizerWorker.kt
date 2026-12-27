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
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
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
        private const val BATCH_SIZE = 50
        private const val MAX_PENDING_URIS = 100
        private const val MIN_CONFIDENCE = 0.75f
        private val organizedNameRegex = Regex("^[a-z0-9_]+_\\d+\\.[a-z0-9]+$")
        private val ocrTokenRegex = Regex("[A-Za-z\u0900-\u097F]{3,}")

        private val genericLabels = setOf(
            "hand", "hands", "finger", "fingers", "arm", "arms", "skin",
            "person", "human", "clothing", "smile", "face", "head",
            "snapshot", "photography", "graphics", "font", "design"
        )

        private val ocrStopWords = setOf(
            "the", "and", "for", "with", "from", "www", "http", "https", "com"
        )

        private val latinRecognizer by lazy {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        private val devanagariRecognizer by lazy {
            TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }
        private val imageLabeler by lazy {
            ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
        }
    }

    override suspend fun doWork() = withContext(Dispatchers.IO) {
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val processed = prefs.getStringSet(PROCESSED, emptySet())?.toMutableSet() ?: mutableSetOf()
        val pending = prefs.getStringSet(PENDING_WRITE_URIS, emptySet())?.toMutableSet() ?: mutableSetOf()
        val candidates = queryMedia()

        var completed = 0
        var hasRemaining = false

        for (item in candidates) {
            val key = "${item.id}:${item.isVideo}"
            if (processed.contains(key)) continue

            if (completed >= BATCH_SIZE) {
                hasRemaining = true
                break
            }

            if (item.mimeType.equals("image/svg+xml", ignoreCase = true) || item.extension == "svg") {
                pending.remove(item.uri.toString())
                processed.add(key)
                continue
            }

            if (looksAlreadyOrganized(item.displayName, item.id)) {
                pending.remove(item.uri.toString())
                processed.add(key)
                continue
            }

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
                pending.remove(item.uri.toString())
                processed.add(key)
                completed++
            } catch (e: NeedsUserWritePermissionException) {
                if (pending.size < MAX_PENDING_URIS) {
                    pending.add(e.uri.toString())
                }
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
                processed.add(key)
                completed++
            } finally {
                bitmap?.recycle()
            }
        }

        prefs.edit()
            .putStringSet(PROCESSED, processed)
            .putStringSet(PENDING_WRITE_URIS, pending)
            .apply()

        if (hasRemaining) {
            scheduleNextAutoBatch()
        } else {
            ensurePeriodicFallback()
        }

        Result.success()
    }

    private fun scheduleNextAutoBatch() {
        val next = OneTimeWorkRequestBuilder<OrganizerWorker>().build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            ONE_TIME_NAME,
            ExistingWorkPolicy.REPLACE,
            next
        )
    }

    private fun ensurePeriodicFallback() {
        val periodic = PeriodicWorkRequestBuilder<OrganizerWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodic
        )
    }

    private fun looksAlreadyOrganized(displayName: String, id: Long): Boolean {
        val lower = displayName.lowercase(Locale.US)
        val ext = lower.substringAfterLast('.', "")
        return lower.startsWith("organized_media_") ||
            lower.startsWith("media_") ||
            lower.endsWith("_$id.$ext") ||
            organizedNameRegex.matches(lower)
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
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim / sampleSize > 1024) sampleSize *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    }

    private fun identifyOnDevice(bitmap: Bitmap): String? {
        val image = InputImage.fromBitmap(bitmap, 0)
        val ocrText = try {
            val latinResult = Tasks.await(latinRecognizer.process(image), 20, TimeUnit.SECONDS).text
            val devanagariResult = Tasks.await(devanagariRecognizer.process(image), 20, TimeUnit.SECONDS).text
            "$latinResult $devanagariResult".trim()
        } catch (_: Exception) {
            ""
        }

        val currencyName = detectIndianCurrency(ocrText)
        if (currencyName != null) return currencyName

        val labels = try {
            Tasks.await(imageLabeler.process(image), 20, TimeUnit.SECONDS)
        } catch (_: Exception) {
            emptyList()
        }

        val bestSpecificLabel = labels
            .sortedByDescending { it.confidence }
            .firstOrNull { label ->
                val lower = label.text.lowercase(Locale.US).trim()
                val isGeneric = lower in genericLabels
                val requiredConf = if (isGeneric) 0.96f else MIN_CONFIDENCE
                !isGeneric && label.confidence >= requiredConf
            }

        if (bestSpecificLabel != null) {
            return bestSpecificLabel.text
        }

        val ocrFallback = extractCleanOcrKeyword(ocrText)
        if (ocrFallback != null) return "doc_$ocrFallback"

        return null
    }

    private fun extractCleanOcrKeyword(rawText: String): String? {
        if (rawText.isBlank()) return null
        val words = ocrTokenRegex.findAll(rawText)
            .map { it.value.lowercase(Locale.ROOT) }
            .filter { token -> token.length in 3..16 && token !in ocrStopWords }
            .distinct()
            .take(2)
            .toList()
        if (words.isEmpty()) return null
        return words.joinToString("_")
    }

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
