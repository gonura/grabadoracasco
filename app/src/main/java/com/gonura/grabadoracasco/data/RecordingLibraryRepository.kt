package com.gonura.grabadoracasco.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.gonura.grabadoracasco.audio.AudioFileWriter

data class AudioRecordingItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val formatTag: String,
    val bookmarksMs: List<Long>
)

class RecordingLibraryRepository(
    private val context: Context,
    private val bookmarkStore: BookmarkStore
) {

    fun loadRecordings(): List<AudioRecordingItem> {
        val list = mutableListOf<AudioRecordingItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_ADDED
        )

        val selection: String
        val args: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
            args = arrayOf("%${AudioFileWriter.FOLDER_NAME}%")
        } else {
            selection = "${MediaStore.Audio.Media.DATA} LIKE ?"
            args = arrayOf("%${AudioFileWriter.FOLDER_NAME}%")
        }

        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "Audio.m4a"
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val ext = name.substringAfterLast('.', "m4a").uppercase()
                    val formatTag = if (ext == "OGG") "OPUS" else ext

                    list.add(
                        AudioRecordingItem(
                            id = id,
                            uri = uri,
                            displayName = name,
                            durationMs = cursor.getLong(durCol),
                            sizeBytes = cursor.getLong(sizeCol),
                            dateAddedSec = cursor.getLong(dateCol),
                            formatTag = formatTag,
                            bookmarksMs = bookmarkStore.getBookmarks(name)
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun renameRecording(item: AudioRecordingItem, newBaseName: String): Boolean {
        val sanitized = newBaseName.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (sanitized.isEmpty()) return false
        val ext = item.displayName.substringAfterLast('.', "")
        val finalName = if (ext.isNotEmpty() && !sanitized.endsWith(".$ext", ignoreCase = true)) {
            "$sanitized.$ext"
        } else {
            sanitized
        }

        return try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, finalName)
            }
            val updated = context.contentResolver.update(item.uri, values, null, null)
            if (updated > 0) {
                bookmarkStore.renameKey(item.displayName, finalName)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun deleteRecording(item: AudioRecordingItem): Boolean {
        return try {
            val deleted = context.contentResolver.delete(item.uri, null, null)
            if (deleted > 0) {
                bookmarkStore.deleteBookmarks(item.displayName)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
