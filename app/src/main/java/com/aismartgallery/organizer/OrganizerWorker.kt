package com.aismartgallery.organizer

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class OrganizerWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val PERIODIC_NAME = "gallery_organizer_periodic"
        const val ONE_TIME_NAME = "gallery_organizer_one_batch"
        private const val PREFS = "gallery_organizer_state"
        private const val PROCESSED = "processed_media_ids"
        private const val BATCH_SIZE = 5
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
            try {
                val bitmap = makePreview(item.uri, item.isVideo)
                if (bitmap == null) {
                    GalleryHistory.add(applicationContext, item.displayName, "", "FAILED", "Preview could not be created")
                    processed.add(key)
                    completed++
                    continue
                }
                val description = requestAiDescription(bitmap, item.mimeType)
                bitmap.recycle()
                val newName = safeFileName(description, item.extension, item.id)
                renameOriginal(item.uri, newName)
                GalleryHistory.add(applicationContext, item.displayName, newName, "RENAMED")
                processed.add(key)
                completed++
            } catch (e: Exception) {
                GalleryHistory.add(applicationContext, item.displayName, "", "FAILED", e.message ?: "Unknown error")
                // Failed media remains eligible for retry in a later batch.
                completed++
            }
        }
        prefs.edit().putStringSet(PROCESSED, processed).apply()
        Result.success()
    }

    private data class MediaItem(val id: Long, val uri: Uri, val isVideo: Boolean, val mimeType: String, val extension: String, val displayName: String)

    private fun queryMedia(): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        val resolver = applicationContext.contentResolver
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to false,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to true
        )
        for ((collection, isVideo) in collections) {
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DISPLAY_NAME)
            resolver.query(collection, projection, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cursor ->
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
            } finally { retriever.release() }
        } else {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        }
    }

    private fun requestAiDescription(bitmap: Bitmap, mimeType: String): String {
        require(!BuildConfig.AI_BACKEND_URL.contains("YOUR-SERVER")) { "AI server is not configured yet" }
        val resized = Bitmap.createScaledBitmap(bitmap, minOf(bitmap.width, 768), minOf(bitmap.height, 768), true)
        val bytes = ByteArrayOutputStream().use { out -> resized.compress(Bitmap.CompressFormat.JPEG, 78, out); out.toByteArray() }
        if (resized !== bitmap) resized.recycle()
        val payload = JSONObject().put("imageBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            .put("mimeType", mimeType).toString().toByteArray(Charsets.UTF_8)
        val connection = (URL(BuildConfig.AI_BACKEND_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer ${BuildConfig.AI_BACKEND_TOKEN}")
        }
        try {
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream.bufferedReader().use { it.readText() }
            check(code in 200..299) { "AI service returned HTTP $code: $response" }
            return JSONObject(response).getString("description")
        } finally { connection.disconnect() }
    }

    private fun safeFileName(description: String, extension: String, id: Long): String {
        val clean = description.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(55)
            .ifBlank { "organized_media" }
        return "${clean}_${id}.$extension"
    }

    private fun renameOriginal(uri: Uri, newName: String) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, newName) }
        val updated = applicationContext.contentResolver.update(uri, values, null, null)
        check(updated > 0) { "Android did not allow renaming this media item" }
    }
}
