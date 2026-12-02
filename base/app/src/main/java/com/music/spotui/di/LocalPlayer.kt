package com.music.spotui.di

import androidx.compose.runtime.mutableStateOf
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.spotui.data.local.LocalTrack

/**
 * Plays the device's own audio files (Local Files). While it plays, the Spotify engine is
 * paused and SongPlayer routes the controls here (player, mini player, notification);
 * playing anything from Spotify again hands back to the engine.
 */
object LocalPlayer {
    /** Local playback is the current source. */
    val active = mutableStateOf(false)
    /** The play order, kept in step with the player's items (shuffle reorders it, see [setShuffle]). */
    private val tracks = mutableListOf<LocalTrack>()
    /** The order before shuffle, to go back to. */
    private var unshuffled: List<LocalTrack>? = null
    /** Where the queue comes from (Local Files, Downloaded…), shown in the player. */
    var contextName: String = ""
        private set
    var contextUri: String = ""
        private set
    @Volatile var fallbackMode: Boolean = false
        private set
    /** Covering a Spotify stall with the saved copy: the song after it goes back to Spotify. */
    @Volatile private var rescue = false
    val rescuing: Boolean get() = rescue
    private var exo: ExoPlayer? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun player(): ExoPlayer = exo ?: ExoPlayer.Builder(Graph.app)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setHandleAudioBecomingNoisy(true)
        // Downloaded songs are encrypted files: the player reads them through the decrypting source.
        .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
            com.music.spotui.data.offline.OfflineCrypto.Factory(Graph.app)))
        .build().also { p ->
            p.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = publish()
                override fun onAudioSessionIdChanged(audioSessionId: Int) = AudioFx.attachSession(audioSessionId)
                // A file or stream that cannot play: never left silent.
                // Reported (Timeless, 2 Dec): the phone's copy went quiet when the Spotify page
                // started the same song — Android gave the page the speaker and paused this one.
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && active.value)
                        SongPlayer.onLocalFocusLost()
                }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    app.myspoti.host.android.Logbook.log("phone's player error: ${error.errorCodeName}")
                    if (active.value) SongPlayer.onLocalSilence("error ${error.errorCodeName}")
                }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                        current()?.let { SongPlayer.onLocalNext(it) }
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && handover) { finishHandover(); return }
                    if (playbackState == Player.STATE_ENDED && rescue) { SongPlayer.afterRescue(1); return }
                    if (playbackState == Player.STATE_ENDED && fallbackMode && !p.hasNextMediaItem() && p.repeatMode == Player.REPEAT_MODE_OFF) {
                        SongPlayer.advanceFallbackQueue(1)
                    }
                }
            })
            exo = p
            AudioFx.attachSession(p.audioSessionId)
        }

    fun play(list: List<LocalTrack>, index: Int, shuffle: Boolean = false, context: String? = null, contextUri: String = "", fallback: Boolean = false, rescue: Boolean = false, handoverFromMs: Long? = null) {
        if (list.isEmpty()) return
        // A hand-over from Spotify: Spotify keeps playing until this file is loaded, then the
        // switch happens at Spotify's position at that instant (no gap to hear).
        handover = handoverFromMs != null
        if (!handover) SongPlayer.pauseEngineForLocal()
        tracks.clear(); tracks.addAll(list); unshuffled = null
        contextName = context ?: Graph.app.getString(app.myspoti.engine.R.string.local_files_title)
        this.contextUri = contextUri
        fallbackMode = fallback
        this.rescue = rescue
        active.value = true
        val p = player()
        p.shuffleModeEnabled = false
        p.setMediaItems(list.map(::item), index.coerceIn(0, list.lastIndex), handoverFromMs ?: 0L)
        p.prepare()
        if (shuffle) setShuffle(true)
        if (handover) {
            p.playWhenReady = false
            // Not loaded within 2 s: switched anyway.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ finishHandover() }, 2_000)
        } else p.play()
    }

    @Volatile private var handover = false
    /** Loading for a hand-over: Spotify still the one heard. */
    val inHandover: Boolean get() = handover
    private fun finishHandover() {
        if (!handover || !active.value) return
        handover = false
        val p = exo ?: return
        p.seekTo(SongPlayer.enginePosition() + 60)
        p.play()
        SongPlayer.pauseEngineForLocal()
    }

    /** Back to Spotify: stop and forget the local queue. */
    fun stop(why: String = "") {
        if (!active.value) return
        // For a report on music stopping: what took the phone's player off.
        if (why.isNotEmpty()) app.myspoti.host.android.Logbook.log("phone's player stops: $why")
        active.value = false
        fallbackMode = false
        rescue = false
        handover = false
        exo?.let { it.stop(); it.clearMediaItems() }
        tracks.clear(); unshuffled = null
        SongPlayer.restoreEngineQueue()
    }

    fun resume() { exo?.play() }
    fun pause() { exo?.pause() }
    fun next() {
        if (rescue) { SongPlayer.afterRescue(1); return }
        exo?.let {
            if (it.hasNextMediaItem()) it.seekToNextMediaItem()
            else if (fallbackMode) SongPlayer.advanceFallbackQueue(1)
        }
    }
    fun previous() {
        exo?.let {
            if (it.currentPosition > 3000) it.seekTo(0)
            else if (rescue) SongPlayer.afterRescue(-1)
            else if (it.hasPreviousMediaItem()) it.seekToPreviousMediaItem()
            else if (fallbackMode) SongPlayer.advanceFallbackQueue(-1)
            else it.seekTo(0)
        }
    }
    fun seekTo(ms: Long) { exo?.seekTo(ms) }
    /** Next song, and playing again after an error (an errored player stays stopped). */
    fun nextAndPlay() {
        next()
        exo?.let { if (it.playbackState == Player.STATE_IDLE) it.prepare(); it.play() }
    }
    /**
     * Shuffle reorders the songs after the current one (and off puts the list's order back),
     * so the queue shown is the order that really plays and can be edited like any list.
     */
    fun setShuffle(on: Boolean) {
        val p = exo ?: return
        if (on == (unshuffled != null) || tracks.isEmpty()) return
        val cur = p.currentMediaItemIndex.coerceIn(0, tracks.lastIndex)
        if (on) {
            unshuffled = tracks.toList()
            arrange(tracks.subList(0, cur + 1).toList() + tracks.subList(cur + 1, tracks.size).shuffled())
        } else {
            val before = unshuffled.orEmpty()
            unshuffled = null
            arrange(before.filter { b -> tracks.any { it === b } } + tracks.filter { t -> before.none { it === t } })
        }
    }

    val shuffled get() = unshuffled != null

    /** The songs after the current one, in play order, with their index in the list. */
    fun upcoming(): List<Pair<Int, LocalTrack>> {
        val i = exo?.currentMediaItemIndex ?: return emptyList()
        return (i + 1 until tracks.size).map { it to tracks[it] }
    }

    fun skipTo(index: Int) { exo?.let { if (index in tracks.indices) { it.seekTo(index, 0L); it.play() } } }

    /** Moves the song at [from] so it ends at [to] (indices of the list after the move). */
    fun move(from: Int, to: Int) {
        val p = exo ?: return
        if (from !in tracks.indices || to !in tracks.indices || from == to) return
        p.moveMediaItem(from, to)
        tracks.add(to, tracks.removeAt(from))
        publish()
    }

    /** Moves the song at [from] right after the current one. */
    fun moveNext(from: Int) { exo?.let { val cur = it.currentMediaItemIndex; move(from, if (from > cur) cur + 1 else cur) } }

    fun remove(index: Int) {
        val p = exo ?: return
        if (index !in tracks.indices || index == p.currentMediaItemIndex) return
        p.removeMediaItem(index)
        val t = tracks.removeAt(index)
        unshuffled = unshuffled?.filterNot { it === t }
        publish()
    }

    /** Puts the player's items in [target]'s order with moves only, so the current song keeps playing. */
    private fun arrange(target: List<LocalTrack>) {
        val p = exo ?: return
        for (k in target.indices) {
            val j = (k until tracks.size).firstOrNull { tracks[it] === target[k] } ?: continue
            if (j != k) { p.moveMediaItem(j, k); tracks.add(k, tracks.removeAt(j)) }
        }
        publish()
    }

    private fun item(t: LocalTrack) = MediaItem.Builder().setUri(t.uri).setMediaId(t.id.toString())
        .setMediaMetadata(MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).build()).build()
    fun setRepeatMode(mode: Int) {
        exo?.repeatMode = when (mode) { 1 -> Player.REPEAT_MODE_ALL; 2 -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF }
    }
    fun isPlaying() = exo?.isPlaying == true
    /** Wants to play but is loading (or stopped by an error): no sound. */
    fun stuck(): Boolean = exo?.let { it.playWhenReady && (it.playbackState == Player.STATE_BUFFERING || it.playbackState == Player.STATE_IDLE) } == true
    fun position() = exo?.currentPosition ?: 0L
    fun duration() = exo?.duration?.takeIf { it > 0 } ?: current()?.durationMs ?: 0L
    fun current(): LocalTrack? = exo?.currentMediaItemIndex?.let { tracks.getOrNull(it) }

    private fun publish() {
        if (!active.value) return
        val t = current() ?: return
        SongPlayer.onLocalState(t, exo?.playWhenReady == true, position(), duration())
        SongPlayer.onLocalQueue(t, upcoming())
    }
}
