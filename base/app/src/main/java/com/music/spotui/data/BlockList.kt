package com.music.spotui.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.spotui.di.Graph

/**
 * Songs and artists the user never wants to hear (the song's ⋮ menu): skipped wherever they come
 * up by themselves — in a playlist, a radio, autoplay, saved songs. A song picked by hand still plays.
 */
object BlockList {
    private fun prefs() = Graph.app.getSharedPreferences("block_list", android.content.Context.MODE_PRIVATE)

    var songs by mutableStateOf(prefs().getStringSet("songs", emptySet())!!.toSet())
        private set
    /** Artist names, lower case. */
    var artists by mutableStateOf(prefs().getStringSet("artists", emptySet())!!.toSet())
        private set

    private fun key(artist: String) = artist.substringBefore(",").trim().lowercase()

    fun songBlocked(id: String?) = !id.isNullOrBlank() && id in songs
    fun artistBlocked(artist: String?) = !artist.isNullOrBlank() && key(artist) in artists

    /** [id] or its (first) [artist] is blocked. Any artist of "A, B" counts. */
    fun blocks(id: String?, artist: String?): Boolean =
        songBlocked(id) || (!artist.isNullOrBlank() && artist.split(",").any { it.trim().lowercase() in artists })

    fun setSong(id: String, blocked: Boolean) {
        songs = if (blocked) songs + id else songs - id
        prefs().edit().putStringSet("songs", songs).apply()
    }

    fun setArtist(artist: String, blocked: Boolean) {
        val k = key(artist).ifBlank { return }
        artists = if (blocked) artists + k else artists - k
        prefs().edit().putStringSet("artists", artists).apply()
    }

    fun clear() {
        songs = emptySet(); artists = emptySet()
        prefs().edit().clear().apply()
    }
}
