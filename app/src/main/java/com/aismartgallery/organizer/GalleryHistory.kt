package com.aismartgallery.organizer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object GalleryHistory {
    private const val PREFS = "gallery_organizer_state"
    private const val KEY_HISTORY = "rename_history"
    private const val KEY_SCANNED = "total_scanned"
    private const val KEY_RENAMED = "total_renamed"
    private const val KEY_FAILED = "total_failed"
    private const val KEY_CURRENT = "current_file"

    fun add(context: Context, oldName: String, newName: String, status: String, detail: String = "") {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val history = try { JSONArray(prefs.getString(KEY_HISTORY, "[]")) } catch (_: Exception) { JSONArray() }
        val item = JSONObject()
            .put("oldName", oldName)
            .put("newName", newName)
            .put("status", status)
            .put("detail", detail)
            .put("time", System.currentTimeMillis())
        history.put(item)
        while (history.length() > 200) history.remove(0)
        val editor = prefs.edit().putString(KEY_HISTORY, history.toString())
            .putInt(KEY_SCANNED, prefs.getInt(KEY_SCANNED, 0) + 1)
        if (status == "RENAMED") editor.putInt(KEY_RENAMED, prefs.getInt(KEY_RENAMED, 0) + 1)
        if (status == "FAILED") editor.putInt(KEY_FAILED, prefs.getInt(KEY_FAILED, 0) + 1)
        editor.remove(KEY_CURRENT).apply()
    }

    fun setCurrent(context: Context, name: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CURRENT, name).apply()
    }

    fun snapshot(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject()
            .put("scanned", prefs.getInt(KEY_SCANNED, 0))
            .put("renamed", prefs.getInt(KEY_RENAMED, 0))
            .put("failed", prefs.getInt(KEY_FAILED, 0))
            .put("current", prefs.getString(KEY_CURRENT, "") ?: "")
            .put("history", JSONArray(prefs.getString(KEY_HISTORY, "[]")))
    }
}
