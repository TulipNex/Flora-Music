package com.example.utils

import android.content.Context

/**
 * Remembers songs whose lyrics were edited inside the app so that library scans,
 * cached online lyrics, and remote providers never replace the latest manual edit.
 */
object ManualLyricsStore {
    private const val PREFS = "flora_prefs"
    private const val KEY_PREFIX = "manual_lyrics_"

    fun mark(context: Context, songId: Long, savedAt: Long) {
        prefs(context).edit().putLong(KEY_PREFIX + songId, savedAt).apply()
    }

    fun savedAt(context: Context, songId: Long): Long =
        prefs(context).getLong(KEY_PREFIX + songId, 0L)

    fun isManual(context: Context, songId: Long): Boolean = savedAt(context, songId) > 0L

    fun clear(context: Context, songId: Long) {
        prefs(context).edit().remove(KEY_PREFIX + songId).apply()
    }

    fun clearAll(context: Context) {
        val prefs = prefs(context)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(KEY_PREFIX) }.forEach { editor.remove(it) }
        editor.apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
