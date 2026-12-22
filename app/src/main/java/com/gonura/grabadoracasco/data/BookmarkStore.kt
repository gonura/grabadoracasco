package com.gonura.grabadoracasco.data

import android.content.Context

class BookmarkStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveBookmarks(fileName: String, timestampsMs: List<Long>) {
        if (timestampsMs.isEmpty()) return
        val serialized = timestampsMs.sorted().joinToString(",")
        prefs.edit().putString(fileName, serialized).apply()
    }

    fun getBookmarks(fileName: String): List<Long> {
        val raw = prefs.getString(fileName, null) ?: return emptyList()
        return raw.split(",").mapNotNull { it.toLongOrNull() }.sorted()
    }

    fun renameKey(oldName: String, newName: String) {
        val existing = prefs.getString(oldName, null) ?: return
        prefs.edit().remove(oldName).putString(newName, existing).apply()
    }

    fun deleteBookmarks(fileName: String) {
        prefs.edit().remove(fileName).apply()
    }

    companion object {
        private const val PREFS_NAME = "grabadoracasco_bookmarks"
    }
}
