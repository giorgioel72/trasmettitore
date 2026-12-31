package com.radiopizzo.tx

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object PlaylistStore {
    private const val PREFS_NAME = "tx_prefs"
    private const val KEY_PLAYLIST = "playlist_json"

    fun load(context: Context): MutableList<PlaylistTrack> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PLAYLIST, null) ?: return mutableListOf()
        val result = mutableListOf<PlaylistTrack>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val uri = obj.optString("uri")
                val title = obj.optString("title", "Brano")
                if (uri.isNotBlank()) result.add(PlaylistTrack(uri, title))
            }
        }
        return result
    }

    fun save(context: Context, tracks: List<PlaylistTrack>) {
        val arr = JSONArray()
        tracks.forEach { track ->
            arr.put(JSONObject().apply {
                put("uri", track.uri)
                put("title", track.title)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PLAYLIST, arr.toString())
            .apply()
    }
}
