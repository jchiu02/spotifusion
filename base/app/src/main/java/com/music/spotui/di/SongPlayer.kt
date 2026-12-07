package com.music.spotui.di

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import app.myspoti.api.ItemKind
import app.myspoti.api.MyspotiApi
import app.myspoti.api.PlayerState
import app.myspoti.api.Repeat
import app.myspoti.host.android.MyspotiRuntime
import app.myspoti.host.android.NowPlayingInfo
import app.myspoti.host.android.PlaybackService
import com.music.spotui.data.entity.SongsModel
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * The UI's player facade over [MyspotiApi.player].
 *
 * Screens call playSong / play / pause / seekTo / getCurrentPosition… as before; every
 * command goes to the Web Player through the API, and the state comes back from its
 * flows. Spotify owns the queue, so next/previous/shuffle/repeat are Spotify's.
 * Local Files play in [LocalPlayer]; the controls route there while it is active.
 */
object SongPlayer {
    private const val SPOTIFY_TRACK_PREFIX = "spotify:track:"
    private const val PENDING_MS = 6000L
    /** The end-of-track timer pauses this close to the end (before the next item starts). */
    private const val END_OF_TRACK_MARGIN_MS = 600L
    /** How often the state is read again while another device plays. */
    private const val REMOTE_REFRESH_MS = 3_000L
    /** A transport command that has not answered by then is given up (the next one runs). */
    private const val TRANSPORT_TIMEOUT_MS = 15_000L
    /** How long a play has to show up in the page's state before it is sent again. */
    private const val PLAY_CHECK_MS = 4_000L
    /** A resume of an episode that the page did not take is asked for again after that. */
    private const val EPISODE_RESUME_CHECK_MS = 2_500L
    /** "Next" taps closer than this are sent as one jump. */
    private const val SKIP_BURST_MS = 350L
    /** After a local file starts, engine states this recent still predate the pause. */
    private const val LOCAL_GRACE_MS = 2500L
    private const val TAG = "MspPlayer"
    private const val LIKED_CONTEXT = "spotify:collection:tracks"

    private val api: MyspotiApi get() = MyspotiRuntime.api
    private val scope get() = MyspotiRuntime.scope

    // ── Player state ──
    @Volatile private var playing = false
    private val bufferingState = mutableStateOf(false)
    /** Observable startup state: visual lookups wait for the audio transport. */
    val isBuffering: Boolean get() = bufferingState.value

    /**
     * An ad break is on (T4). The page publishes no track while one plays — the song before it
     * stays in the state, buffering — so the screens show this instead of that stale song.
     */
    private val adState = mutableStateOf(false)
    val adPlaying: Boolean get() = adState.value
    @Volatile private var durationMs = 0L
    @Volatile private var positionMs = 0L
    @Volatile private var positionAt = 0L
    @Volatile var currentTrackId: String = ""
        private set
    @Volatile var currentContextUri: String = ""
        private set
    @Volatile private var stateSeen = false

    // A track the user just picked: the player reports the previous one for a moment,
    // which must not overwrite the optimistic now-playing state.
    @Volatile private var pendingTrackId: String? = null
    @Volatile private var pendingItemUri: String? = null
    @Volatile private var pendingUntil = 0L

    // After play / pause the player reports the old state for a moment; keep the requested one.
    @Volatile private var wantPlayingUntil = 0L
    @Volatile private var wantPausedUntil = 0L

    private fun intendPlaying() { wantPlayingUntil = SystemClock.elapsedRealtime() + 4000; wantPausedUntil = 0; userWantsPlaying = true; userMovedAt = SystemClock.elapsedRealtime() }

    // ── A song from outside the playlist cutting in ──
    // Reported: listening to a song of the user's own playlist, another song not in it started
    // (an ad left out on Spotify's side sent the player to a song Spotify picked). While a playlist
    // plays, a song nobody picked or queued that is not in it is replaced by the playlist's next.
    @Volatile private var userMovedAt = 0L
    @Volatile private var durationOfPrevious = 0L
    @Volatile private var offListFixedAt = 0L
    /** When the network last went away or changed (Wi-Fi off, the Tube). */
    @Volatile private var netChangedAt = 0L
    private const val NET_CHANGE_GUARD_MS = 45_000L
    private const val USER_MOVE_GRACE_MS = 6_000L
    private const val OFF_LIST_GAP_MS = 10_000L

    private fun guardOffList(prevId: String, s: PlayerState, prevPosition: Long) {
        val item = s.item ?: return
        if (item.kind != app.myspoti.api.ItemKind.TRACK) return
        val ctx = s.contextUri.orEmpty()
        val newId = trackIdOf(item.uri)
        if (prevId.isBlank() || newId.isBlank() || newId == prevId) return
        val now = SystemClock.elapsedRealtime()
        // The user's own pick, skip or queued song; or the guard acted a moment ago.
        if (now - userMovedAt < USER_MOVE_GRACE_MS || now - offListFixedAt < OFF_LIST_GAP_MS) return
        if (item.provider == "queue") return
        if (LocalPlayer.active.value || _activeDevice.value != null || adState.value) return
        // Reported: Wi-Fi off, and the page went back to an earlier song (Spotify's server still
        // held the song from before the switch). Moved by nobody just after a network change, in
        // the middle of the song: the song that was playing goes on where it was.
        val prevDuration0 = durationOfPrevious
        val midSong = prevDuration0 <= 0 || prevPosition < prevDuration0 - 5_000
        if (now - netChangedAt < NET_CHANGE_GUARD_MS && midSong && prevPosition > 0) {
            offListFixedAt = now
            val back = currentContextUri.ifBlank { ctx }
            app.myspoti.host.android.Logbook.log("${item.name} came in after the network changed, nobody chose it: back to the song that was playing, at ${prevPosition / 1000}s")
            transport {
                if (back.isNotBlank()) api.player.play(back, trackUri = SPOTIFY_TRACK_PREFIX + prevId, positionMs = prevPosition)
                else api.player.play(SPOTIFY_TRACK_PREFIX + prevId, positionMs = prevPosition)
            }
            return
        }
        // Another list than the one the user was in, and nobody chose it. Reported: Tokyo Drift
        // playing, an ad, the page reloaded to get past it, and Spotify's session came back on a
        // playlist from earlier in the day (one of its songs played). The user's list comes back,
        // on the song that was cut where it was cut, or on the song after it when it had ended.
        val userCtx = currentContextUri
        if (userCtx.startsWith("spotify:playlist:") || userCtx.startsWith("spotify:album:")) {
            if (ctx != userCtx && item.provider != "autoplay") {
                offListFixedAt = now
                val prevDuration = durationOfPrevious
                val ended = prevDuration > 0 && prevPosition >= prevDuration - 5_000
                val ids = QueuePreloader.playlistIds(userCtx)
                val nextId = ids?.let { l -> l.indexOf(prevId).takeIf { it >= 0 && it < l.lastIndex }?.let { l[it + 1] } }
                if (ended && nextId != null) {
                    app.myspoti.host.android.Logbook.log("${item.name} from another list nobody chose: back to the user's list, its next song")
                    transport { api.player.play(userCtx, trackUri = SPOTIFY_TRACK_PREFIX + nextId) }
                } else {
                    app.myspoti.host.android.Logbook.log("${item.name} from another list nobody chose: back to the song that was cut, at ${prevPosition / 1000}s")
                    transport { api.player.play(userCtx, trackUri = SPOTIFY_TRACK_PREFIX + prevId, positionMs = prevPosition.takeIf { !ended } ?: 0L) }
                }
                return
            }
        }
        val ids = QueuePreloader.playlistIds(ctx) ?: return
        if (newId in ids) return
        // Another copy of a listed song (a relinked id) is that song, not one from outside.
        if (_queue.value.current?.spotifyTrackId?.let { it in ids } == true) return
        if (QueuePreloader.playlistHasTitle(ctx, item.name)) return
        val at = ids.indexOf(prevId)
        // The playlist's last song: what comes after it is autoplay (Settings), not this guard's.
        if (at < 0 || at >= ids.lastIndex) return
        val next = if (s.shuffle) {
            // Shuffle: the first song Spotify lines up that is in the playlist.
            (_queue.value.queued + _queue.value.nextUp).map { it.song.spotifyTrackId }.firstOrNull { it.isNotBlank() && it in ids && it != prevId }
        } else ids.drop(at + 1).firstOrNull { it.isNotBlank() }
        next ?: return
        offListFixedAt = now
        app.myspoti.host.android.Logbook.log("${item.name} is not in the playlist and nobody picked it: playing the playlist's next song ($next) instead")
        transport { api.player.play(ctx, trackUri = SPOTIFY_TRACK_PREFIX + next) }
    }
    private fun intendPaused() { wantPausedUntil = SystemClock.elapsedRealtime() + 1500; wantPlayingUntil = 0; userWantsPlaying = false }

    // ── Pauses nobody asked for ──
    // True from a play / pick / skip until a pause the app itself sends (the user's, headphones
    // out, the sleep timer, the end with autoplay off). A pause the page reports in between was
    // not asked for (the page stalled, Spotify paused it): playback is resumed.
    @Volatile private var userWantsPlaying = false
    private val autoResumes = ArrayList<Long>()
    @Volatile private var autoResumeQueued = false
    private const val AUTO_RESUME_CHECK_MS = 1_000L
    private const val AUTO_RESUME_MAX = 3
    private const val AUTO_RESUME_WINDOW_MS = 60_000L

    private fun checkUnaskedPause(s: PlayerState) {
        val item = s.item ?: run { checkNothingPlays(); return }
        if (!s.isPaused || !userWantsPlaying || autoResumeQueued || adFree) return
        if (item.kind != app.myspoti.api.ItemKind.TRACK && item.kind != app.myspoti.api.ItemKind.EPISODE) return
        // The end of the list: nothing to go on with.
        val d = item.durationMs
        if (d > 0 && s.positionAt(System.currentTimeMillis()) >= d - 3_000) return
        autoResumeQueued = true
        main.postDelayed({
            autoResumeQueued = false
            val st = api.player.state.value ?: return@postDelayed
            if (!st.isPaused || !userWantsPlaying || LocalPlayer.active.value || adState.value) return@postDelayed
            // Another device of the account took over (the Spotify app, a speaker): not fought.
            if (_activeDevice.value != null) return@postDelayed
            // Spotify limiting this client: resuming would only be refused.
            if (MyspotiRuntime.isStarted && MyspotiRuntime.spotify.player.playbackHeld()) return@postDelayed
            // A call, or another app playing sound (a video): it has the speaker now.
            val am = Graph.app.getSystemService(android.media.AudioManager::class.java)
            if (am != null && (am.mode == android.media.AudioManager.MODE_IN_CALL ||
                    am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION || am.isMusicActive)) return@postDelayed
            val now = SystemClock.elapsedRealtime()
            autoResumes.removeAll { now - it > AUTO_RESUME_WINDOW_MS }
            if (autoResumes.size >= AUTO_RESUME_MAX) {
                app.myspoti.host.android.Logbook.log("paused again after $AUTO_RESUME_MAX resumes in a minute: left paused")
                userWantsPlaying = false
                return@postDelayed
            }
            autoResumes += now
            app.myspoti.host.android.Logbook.log("paused without being asked (${st.item?.name}): resuming")
            wantPlayingUntil = now + 4000
            playing = true; positionAt = now
            transport { api.player.resume() }
        }, AUTO_RESUME_CHECK_MS)
    }

    /**
     * The page reports nothing at all while the user wants music: seen after a reload that got past
     * an ad ("ad break over: nothing", the session left without a song). The song is played again
     * where it was, once, a few seconds later; Spotify refusing it brings the YouTube Music
     * fallback ([playFallbackWithBitChord]) through the refusal path.
     */
    private fun checkNothingPlays() {
        if (!userWantsPlaying || autoResumeQueued || adFree || LocalPlayer.active.value) return
        val trackId = currentTrackId.takeIf { it.isNotBlank() } ?: return
        val ctx = currentContextUri
        val at = getCurrentPosition()
        autoResumeQueued = true
        main.postDelayed({
            autoResumeQueued = false
            val st = api.player.state.value
            if (st?.item != null || !userWantsPlaying || LocalPlayer.active.value || adState.value || _activeDevice.value != null) return@postDelayed
            if (currentTrackId != trackId) return@postDelayed
            val now = SystemClock.elapsedRealtime()
            autoResumes.removeAll { now - it > AUTO_RESUME_WINDOW_MS }
            if (autoResumes.size >= AUTO_RESUME_MAX) return@postDelayed
            autoResumes += now
            app.myspoti.host.android.Logbook.log("nothing plays though music was playing: playing the song again at ${at / 1000}s")
            wantPlayingUntil = now + 4000
            transport {
                if (ctx.isNotBlank()) api.player.play(ctx, trackUri = SPOTIFY_TRACK_PREFIX + trackId, positionMs = at)
                else api.player.play(SPOTIFY_TRACK_PREFIX + trackId, positionMs = at)
            }
        }, NOTHING_PLAYS_CHECK_MS)
    }
    private const val NOTHING_PLAYS_CHECK_MS = 1_000L

    // ── Signal lost (the Tube): the list goes on from the songs kept on this phone ──
    private const val OFFLINE_SWITCH_CHECK_MS = 1_500L

    /** The internet stopped answering (a network still attached, the Tube): hand over at once. */
    fun onInternetGone() { netChangedAt = SystemClock.elapsedRealtime(); main.post { handOverOffline() } }

    /** Called when the phone's network goes away. */
    fun onNetworkLost() {
        netChangedAt = SystemClock.elapsedRealtime()
        // Reported: losing connection gave a brief silence. The song, when saved, moves to the
        // phone at once, while Spotify still plays what it buffered: nothing to hear.
        main.post { seamlessHandover("network lost") }
        // Still offline at both checks: a mobile-data blip (a mast change, 4G to 5G) comes back
        // within a few seconds and must not move the music anywhere.
        main.postDelayed({
            if (com.music.spotui.data.NetProbe.online()) return@postDelayed
            main.postDelayed({ handOverOffline() }, OFFLINE_SWITCH_CHECK_MS)
        }, OFFLINE_SWITCH_CHECK_MS)
    }

    /**
     * Offline, with the song playing not saved: it plays on from what Spotify already loaded. The
     * saved songs after it start only when that runs out (the page buffering for a few seconds)
     * or the song ends, never in its middle; the signal coming back ends the wait.
     */
    private fun followAfterBuffer(trackId: String, after: List<com.music.spotui.data.local.LocalTrack>) {
        var stuckSince = 0L
        val started = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                if (com.music.spotui.data.NetProbe.online()) { app.myspoti.host.android.Logbook.log("signal back: Spotify goes on"); return }
                if (LocalPlayer.active.value || trackId !in currentIds() || !userWantsPlaying) return
                if (SystemClock.elapsedRealtime() - started > FOLLOW_MAX_MS) return
                val now = SystemClock.elapsedRealtime()
                // Offline the page can go on saying "playing, not buffering" while nothing is heard:
                // the player's stall flag (its media element standing still) counts as well.
                // Reported: internet lost, and the next song came before this one had finished.
                // The page says "buffering" as soon as it cannot fetch more, while what it has
                // buffered still plays: only the sound really stopping (the element still) counts.
                // Reported after that: it randomly stopped — "still" is not judged while the page says
                // buffering, so a real stop was never seen. Silent: still, or buffering with the
                // sound not seen moving for 1.5 s.
                val silent = soundStopped(now)
                stuckSince = if (silent) (if (stuckSince == 0L) now else stuckSince) else 0L
                val atEnd = durationMs > 0 && getCurrentPosition() >= durationMs - 1_000
                if (atEnd || (stuckSince != 0L && now - stuckSince >= FOLLOW_STUCK_MS)) {
                    app.myspoti.host.android.Logbook.log("offline: ${if (atEnd) "the song ended" else "Spotify's buffer ran out"}: the saved songs after it play from this phone")
                    val ctx = currentContextUri
                    offlineFallback = true; LocalPlayer.play(after, 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = true)
                    return
                }
                main.postDelayed(this, 1_000)
            }
        }
        main.post(tick)
    }
    private const val FOLLOW_STUCK_MS = 2_000L
    private const val FOLLOW_MAX_MS = 15 * 60_000L

    /**
     * A skip with no signal: the song [by] places on in the planned list (the playlist after the
     * song playing) that is saved on the phone plays, with the saved ones after it queued. False
     * when none is saved (the skip then goes to Spotify as usual).
     */
    private fun skipOffline(by: Int): Boolean {
        val plan = QueuePreloader.plan
        val ids = currentIds()
        val at = plan.indexOfFirst { it in ids }
        if (at < 0) return false
        fun local(id: String) = com.music.spotui.data.offline.OfflineStore.tracks[id]?.let(com.music.spotui.data.offline.OfflineStore::toLocalTrack)
            ?: com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks[id]?.let(com.music.spotui.data.cache.PlaybackCacheStore::toLocalTrack)
        val order = when {
            by > 0 -> plan.drop(at + 1)
            by < 0 -> plan.take(at).reversed()
            else -> plan.drop(at) // the song playing first, then on
        }
        val saved = order.mapNotNull(::local)
        if (saved.isEmpty()) {
            app.myspoti.host.android.Logbook.log("skip with no signal: no saved song ${if (by > 0) "after" else "before"} this one")
            main.post { android.widget.Toast.makeText(Graph.app, "No signal, and the next songs aren't saved yet", android.widget.Toast.LENGTH_SHORT).show() }
            return true
        }
        // Forward: the saved songs after it in order. Back: the previous saved one, then on from there.
        val list = if (by >= 0) saved else listOf(saved.first()) + plan.drop(at).mapNotNull(::local)
        // Resuming the song playing itself: from where it was.
        val from = if (by == 0 && local(plan[at]) != null) getCurrentPosition() else 0L
        intendPlaying()
        val ctx = currentContextUri
        app.myspoti.host.android.Logbook.log("no signal: ${list.first().title} from this phone (${list.size} saved songs)")
        main.post {
            offlineFallback = true; LocalPlayer.play(list, 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = true)
            if (from > 0) LocalPlayer.seekTo(from)
        }
        return true
    }

    // ── Bad signal (online but too slow): the saved copy covers the stall ──
    private const val STALL_RESCUE_MS = 300L
    private var stuckSince = 0L
    @Volatile private var adChangedAt = 0L
    private var lastRepauseAt = 0L
    private var blockCheckedUri = ""
    private var seenUri = ""
    private var seenUriAt = 0L
    /** The song last asked for (picked, skipped to) and when: what a rescue must play. */
    @Volatile private var wantedTrackId = ""
    @Volatile private var wantedContext = ""
    @Volatile private var wantedAt = 0L
    /** The song the silence rescue already moved on from (once per song, no repeated toasts). */
    @Volatile private var silenceSkippedFor = ""
    /** The song playing from the phone because Spotify stalled; Spotify takes the next song back. */
    @Volatile var rescueMode = false
        private set
    private val stallWatch = object : Runnable {
        override fun run() {
            main.postDelayed(this, 200)
            runCatching {
                if (MyspotiRuntime.isStarted && MyspotiRuntime.spotify.player.adCover == null)
                    MyspotiRuntime.spotify.player.adCover = { picked -> coverAd(picked) }
                val now = SystemClock.elapsedRealtime()
                // The phone's own player wants to play and is stuck loading: silence, recovered.
                if (LocalPlayer.active.value && LocalPlayer.stuck() && now - localStartedAt > 2_000) {
                    if (localStuckSince == 0L) localStuckSince = now
                    else if (now - localStuckSince >= 1_000) onLocalSilence("stuck loading 1 s")
                } else localStuckSince = 0L
                val engine = MyspotiRuntime.isStarted
                // Reported: skipping to the next song played an old song (Formula) again and again —
                // a new song loading was taken for a stall. No rescue in the 4 s after any song change.
                val pageUri = _nowPlaying.value.uri
                if (pageUri != seenUri) { seenUri = pageUri; seenUriAt = now }
                // A blocked song (or artist) come up by itself on Spotify: skipped. Picked by hand: plays.
                if (engine && !LocalPlayer.active.value && pageUri.isNotBlank() && pageUri != blockCheckedUri && now - seenUriAt > 300 && !adState.value) {
                    blockCheckedUri = pageUri
                    val id = trackIdOf(pageUri)
                    val picked = id == wantedTrackId && now - wantedAt < 15_000
                    if (!picked && com.music.spotui.data.BlockList.blocks(id, boundState?.singer?.value)) {
                        app.myspoti.host.android.Logbook.log("${boundState?.title?.value ?: id} is on the don't-play list: skipped")
                        command { api.player.next() }
                    }
                }
                val stuck = engine && !LocalPlayer.active.value && userWantsPlaying && !adState.value &&
                    now - seenUriAt > 4_000 &&
                    _activeDevice.value == null && currentTrackId.isNotBlank() &&
                    // Not straight after a pick or a seek: Spotify loading a new song is not a stall.
                    now - userMovedAt > 2_500 &&
                    // Nor the page getting past an ad (it reloads, then plays on by itself).
                    now - adChangedAt > 20_000 &&
                    (isBuffering || MyspotiRuntime.spotify.player.stalled.value)
                val firstStuckSecond = stuck && stuckSince == 0L
                stuckSince = if (stuck) (if (stuckSince == 0L) now else stuckSince) else 0L
                // Silence: the signal is checked at once (the regular check can be 8 s away).
                if (firstStuckSecond) com.music.spotui.data.NetProbe.poke()
                if (stuckSince == 0L || now - stuckSince < STALL_RESCUE_MS) return@runCatching
                stuckSince = 0L
                // Reported: strong signal, then walking out of it, and silence. Whatever the signal
                // says: the song goes on from the phone when it is saved there...
                // Reported: Timeless picked, Spotify stuck, and the song from before (Often) played
                // from the phone. A song just picked is the one rescued, from its start.
                // The song rescued is the one Spotify is on; a pick only when made after Spotify's
                // last song change (it has not got there yet).
                val pageId = trackIdOf(pageUri)
                val picked = wantedTrackId.takeIf { it.isNotBlank() && it != pageId && now - wantedAt < 30_000 && wantedAt > seenUriAt }
                val id = picked ?: pageId.ifBlank { currentTrackId }
                val saved = savedLocal(id)
                if (saved == null) {
                    // ...else, with no signal, the next saved song plays now instead of the silence.
                    // Only when the sound itself stopped (not the page's "buffering" alone): the
                    // part Spotify already buffered plays to its end first.
                    val reallySilent = soundStopped(now)
                    if (reallySilent && !com.music.spotui.data.NetProbe.online() && silenceSkippedFor != id) {
                        silenceSkippedFor = id
                        app.myspoti.host.android.Logbook.log("silence ${STALL_RESCUE_MS} ms with no signal, this song not saved: the next saved song plays")
                        skipOffline(1)
                    }
                    return@runCatching
                }
                val from = if (picked != null) 0L else getCurrentPosition()
                val ctx = if (picked != null) wantedContext.ifBlank { currentContextUri } else currentContextUri
                currentTrackId = id
                app.myspoti.host.android.Logbook.log("weak signal: Spotify stuck ${STALL_RESCUE_MS} ms: ${saved.title} goes on from this phone at ${from / 1000}s")
                rescueMode = true
                if (picked != null) {
                    LocalPlayer.play(listOf(saved), 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = false, rescue = true)
                } else LocalPlayer.play(listOf(saved), 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = false, rescue = true,
                    handoverFromMs = from)
            }
        }
    }

    /**
     * An ad break started: the next song plays at once from the phone when it is saved, while the
     * page reloads past the ad in the background; the song after it streams again. True when covered.
     */
    fun coverAd(pickedId: String?): Boolean {
        if (_activeDevice.value != null) return false
        // A pick during an ad replaces whatever the phone was covering it with.
        if (LocalPlayer.active.value && pickedId == null) return false
        // Reported: an ad after picking a song played another song. The song wanted is the one
        // picked (the ad came in its place, or it was picked a moment ago), else the next one.
        val plan = QueuePreloader.plan
        val justPicked = SystemClock.elapsedRealtime() - userMovedAt < 20_000 && currentTrackId.isNotBlank()
        val nextId = pickedId?.takeIf { it.isNotBlank() }
            ?: currentTrackId.takeIf { justPicked }
            ?: plan.indexOf(currentTrackId).let { at -> plan.getOrNull(if (at >= 0) at + 1 else 1) }
        val saved = nextId?.let(::savedLocal)
        if (saved == null) {
            app.myspoti.host.android.Logbook.log("ad: ${if (nextId == null) "no song known to come" else "$nextId not saved"}, nothing from the phone")
            return false
        }
        userWantsPlaying = true
        val ctx = currentContextUri
        app.myspoti.host.android.Logbook.log("ad: ${saved.title} plays from this phone meanwhile")
        main.post {
            currentTrackId = nextId
            rescueMode = true
            LocalPlayer.play(listOf(saved), 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = false, rescue = true)
        }
        return true
    }

    /**
     * Settings > No ads, no pauses: Spotify's player never plays (so its ads never come). Saved
     * songs play from the phone, the others stream from YouTube Music.
     */
    var adFree by androidx.compose.runtime.mutableStateOf(
        Graph.app.getSharedPreferences("playback_prefs", android.content.Context.MODE_PRIVATE).getBoolean("ad_free", false))
        private set
    fun chooseAdFree(on: Boolean) {
        adFree = on
        Graph.app.getSharedPreferences("playback_prefs", android.content.Context.MODE_PRIVATE).edit().putBoolean("ad_free", on).apply()
    }

    /** Settings > Play saved songs first: a saved song plays from the phone even online. */
    var preferSaved by androidx.compose.runtime.mutableStateOf(
        Graph.app.getSharedPreferences("playback_prefs", android.content.Context.MODE_PRIVATE).getBoolean("prefer_saved", false))
        private set
    fun choosePreferSaved(on: Boolean) {
        preferSaved = on
        Graph.app.getSharedPreferences("playback_prefs", android.content.Context.MODE_PRIVATE).edit().putBoolean("prefer_saved", on).apply()
    }

    /** Playing saved songs because the signal went (not because Spotify refused a song). */
    @Volatile var offlineFallback = false

    /** The Spotify id of a saved song the phone's player plays, or null (a phone file, a YouTube stream). */
    fun spotifyIdOf(t: com.music.spotui.data.local.LocalTrack): String? =
        com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks.keys.firstOrNull { ("cache_" + it).hashCode().toLong() == t.id }
            ?: com.music.spotui.data.offline.OfflineStore.tracks.keys.firstOrNull { com.music.spotui.data.offline.OfflineStore.localIdOf(it) == t.id }

    /** The phone's player moved on to [t] by itself, in a list played offline: online again, it streams. */
    fun onLocalNext(t: com.music.spotui.data.local.LocalTrack) {
        if (com.music.spotui.data.BlockList.blocks(spotifyIdOf(t), t.artist)) {
            app.myspoti.host.android.Logbook.log("${t.title} is on the don't-play list: skipped")
            main.post { LocalPlayer.nextAndPlay() }
            return
        }
        if (!offlineFallback || !LocalPlayer.fallbackMode || !com.music.spotui.data.NetProbe.online()) return
        val id = spotifyIdOf(t) ?: return
        offlineFallback = false
        app.myspoti.host.android.Logbook.log("signal back: ${t.title} streams from Spotify again")
        playSong(SPOTIFY_TRACK_PREFIX + id, contextUri = currentContextUri.ifBlank { null })
    }

    private var localStuckSince = 0L
    private var lastSilenceId = ""
    private var lastSilenceAt = 0L
    /**
     * The phone's player is silent while music is wanted (a saved file that does not play, a
     * YouTube stream that stalled): with a signal the song streams from Spotify where it was,
     * else the next song plays.
     */
    fun onLocalSilence(why: String) {
        localStuckSince = 0L
        val t = LocalPlayer.current()
        val id = t?.let(::spotifyIdOf) ?: currentTrackId.takeIf { it.isNotBlank() }
        val at = LocalPlayer.position()
        val now = SystemClock.elapsedRealtime()
        // The same song silent both ways a moment ago: not bounced again, the next one plays.
        val bounced = id == lastSilenceId && now - lastSilenceAt < 30_000
        lastSilenceId = id.orEmpty(); lastSilenceAt = now
        if (!bounced && id != null && com.music.spotui.data.NetProbe.online() && !(MyspotiRuntime.isStarted && MyspotiRuntime.spotify.player.drmMissing.value)) {
            app.myspoti.host.android.Logbook.log("phone's player silent ($why): ${t?.title ?: id} streams from Spotify at ${at / 1000}s")
            offlineFallback = false; rescueMode = false
            playSong(SPOTIFY_TRACK_PREFIX + id, contextUri = currentContextUri.ifBlank { null }, positionMs = at.takeIf { it > 0 })
        } else {
            app.myspoti.host.android.Logbook.log("phone's player silent ($why): next song")
            LocalPlayer.nextAndPlay()
        }
    }

    /** Spotify's sound really stopped: the element still, or buffering with no movement for 1.5 s. */
    private fun soundStopped(now: Long): Boolean {
        if (!MyspotiRuntime.isStarted) return isBuffering
        val p = MyspotiRuntime.spotify.player
        if (p.stalled.value) return true
        val movedAt = p.soundMovedAt
        return isBuffering && (movedAt == 0L || System.currentTimeMillis() - movedAt > 1_500)
    }

    /**
     * The phone's player lost the speaker. When it went to the app's own Spotify page (it started
     * playing behind the phone's copy), Spotify is paused and the phone's copy plays on; a call or
     * another app keeps the speaker.
     */
    fun onLocalFocusLost() {
        main.post {
            if (!userWantsPlaying || !LocalPlayer.active.value) return@post
            val am = Graph.app.getSystemService(android.media.AudioManager::class.java)
            if (am != null && (am.mode == android.media.AudioManager.MODE_IN_CALL || am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION ||
                    am.mode == android.media.AudioManager.MODE_RINGTONE)) return@post
            val enginePlaying = MyspotiRuntime.isStarted && api.player.state.value?.isPaused == false
            if (!enginePlaying && !LocalPlayer.rescuing && !LocalPlayer.fallbackMode) return@post
            app.myspoti.host.android.Logbook.log("the Spotify page took the speaker from the phone's copy: Spotify paused, the phone plays on")
            if (enginePlaying) command { api.player.pause() }
            main.postDelayed({ if (LocalPlayer.active.value && userWantsPlaying) LocalPlayer.resume() }, 400)
        }
    }

    /** Spotify still playing, the song saved: it goes on from the phone with no gap. */
    fun seamlessHandover(why: String): Boolean {
        if (!MyspotiRuntime.isStarted || LocalPlayer.active.value || !userWantsPlaying || !playing || adState.value || _activeDevice.value != null) return false
        val id = trackIdOf(_nowPlaying.value.uri).ifBlank { return false }
        val saved = savedLocal(id) ?: return false
        val ctx = currentContextUri
        app.myspoti.host.android.Logbook.log("$why: ${saved.title} goes on from this phone, no gap")
        currentTrackId = id
        rescueMode = true
        LocalPlayer.play(listOf(saved), 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = false, rescue = true,
            handoverFromMs = enginePosition() + 300)
        return true
    }

    private fun savedLocal(id: String) =
        com.music.spotui.data.offline.OfflineStore.tracks[id]?.let(com.music.spotui.data.offline.OfflineStore::toLocalTrack)
            ?: com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks[id]?.let(com.music.spotui.data.cache.PlaybackCacheStore::toLocalTrack)

    /**
     * The rescued song ended or was skipped ([by] +1 next, -1 previous): with a good signal the
     * next song streams from Spotify again; still without one, the saved songs carry on.
     */
    fun afterRescue(by: Int) {
        rescueMode = false
        // The list the song was picked in (a pick during an ad comes from another list than the
        // one playing before), else the planned one.
        val picked = lastRequestedContextUri.takeIf { it.isNotBlank() }
            ?.let { c -> QueuePreloader.playlistIds(c)?.takeIf { currentTrackId in it }?.let { c to it } }
        val plan = picked?.second ?: QueuePreloader.plan
        val at = plan.indexOf(currentTrackId)
        val target = if (at >= 0) plan.getOrNull(at + by) else null
        if (!com.music.spotui.data.NetProbe.online()) {
            if (!skipOffline(by)) LocalPlayer.stop("nothing saved after it, no internet")
            return
        }
        val ctx = picked?.first ?: currentContextUri
        app.myspoti.host.android.Logbook.log("back to streaming${target?.let { ": $it" } ?: ""}")
        if (target != null) {
            playSong(SPOTIFY_TRACK_PREFIX + target, contextUri = ctx.ifBlank { null })
        } else {
            // Not in the planned list: Spotify's own next song.
            LocalPlayer.stop()
            userWantsPlaying = true
            command { if (by >= 0) api.player.next() else api.player.previous() }
        }
    }

    private fun handOverOffline() {
        run {
            if (com.music.spotui.data.NetProbe.online()) return
            if (LocalPlayer.active.value || !playing || _activeDevice.value != null || adState.value) return
            val q = _queue.value
            // The whole list ahead as the preloader planned it (the playlist, not only Spotify's
            // few queued songs), when it starts from the song playing.
            val ids0 = currentIds()
            val planned = QueuePreloader.plan.takeIf { it.firstOrNull() in ids0 }
            val ids = (planned ?: (listOfNotNull(q.current?.spotifyTrackId?.takeIf { it.isNotBlank() } ?: currentTrackId) + q.queued.map { it.song.spotifyTrackId } + q.nextUp.map { it.song.spotifyTrackId }))
                .filter { it.isNotBlank() }.distinct()
            val kept = ids.mapNotNull { id ->
                val local = com.music.spotui.data.offline.OfflineStore.tracks[id]?.let(com.music.spotui.data.offline.OfflineStore::toLocalTrack)
                    ?: com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks[id]?.let(com.music.spotui.data.cache.PlaybackCacheStore::toLocalTrack)
                local?.let { id to it }
            }
            // Only when the song playing is itself on the phone: it goes on from where it is.
            // Reported: with it not saved yet, the first saved song further down played instead,
            // a "random" switch in the middle of a song after a blip of mobile signal.
            if (kept.firstOrNull()?.first !in ids0) {
                if (kept.isEmpty()) { app.myspoti.host.android.Logbook.log("signal lost: none of the songs ahead are on this phone"); return }
                app.myspoti.host.android.Logbook.log("signal lost: the song playing is not on this phone: it plays on from Spotify's buffer, then ${kept.size} saved songs follow")
                followAfterBuffer(currentTrackId, kept.map { it.second })
                return
            }
            val from = getCurrentPosition()
            val ctx = currentContextUri
            app.myspoti.host.android.Logbook.log("signal lost: ${kept.size} of ${ids.size} songs ahead play from this phone, from ${from / 1000}s")
            offlineFallback = true; LocalPlayer.play(kept.map { it.second }, 0, context = knownContextName(ctx).ifBlank { "Offline" }, contextUri = ctx, fallback = true)
            if (from > 0) LocalPlayer.seekTo(from)
        }
    }

    private fun resolvePlaying(paused: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < wantPlayingUntil) {
            if (!paused) wantPlayingUntil = 0
            return true
        }
        if (now < wantPausedUntil) {
            if (paused) wantPausedUntil = 0
            return false
        }
        return !paused
    }

    // Context (album/playlist/artist/liked) a track was listed in, so playing it keeps
    // Spotify's own queue and autoplay for that context.
    private val contextRegistry = ConcurrentHashMap<String, String>()

    @Volatile var currentSource: String = "Spotify"
    @Volatile var currentQuality: String = ""

    /** Queue items of the local player (downloads, Local Files). */
    private const val LOCAL = "local"

    /** Spotify's real queue. */
    data class QueueItem(val song: SongsModel, val uri: String, val uid: String, val provider: String)
    data class EngineQueue(
        val current: SongsModel? = null,
        val queued: List<QueueItem> = emptyList(),
        val nextUp: List<QueueItem> = emptyList(),
    )
    private val _queue = mutableStateOf(EngineQueue())
    private var apiQueue: app.myspoti.api.Queue? = null

    /** What the now-playing screen needs beyond the track itself. */
    data class NowPlaying(
        val contextUri: String = "",
        val contextName: String = "",
        val provider: String = "",
        val uri: String = "",
        val explicit: Boolean = false,
        val albumUri: String = "",
        val prev: SongsModel? = null,
        val next: SongsModel? = null,
    )
    private val _nowPlaying = mutableStateOf(NowPlaying())
    val nowPlaying: State<NowPlaying> get() = _nowPlaying
    val engineQueue: State<EngineQueue> get() = _queue

    private val main = Handler(Looper.getMainLooper())
    private var boundState: CurrentSongState? = null

    /** Wires the API's flows into the UI's now-playing state. Call once, on the main thread. */
    fun attachEngine(state: CurrentSongState) {
        boundState = state
        com.music.spotui.data.api.LyricsApi.extraSources =
            com.music.spotui.data.preferences.isLyricsExtraSources(Graph.app)
        restoreLastTrack(state)
        main.post(stallWatch)
        scope.launch { api.player.state.collect { s -> if (acceptsSessionUpdates()) applyState(s) } }
        // Another device plays (the phone as a remote), or the app sits in the background while the
        // page's own reports go quiet: the state is read again every few seconds so the
        // notification, the mini player and the slider keep up. Reported: the notification stopped
        // refreshing in the background — this loop waited for _activeDevice, which only a pull-back
        // sets, so an app started in the background never ran it.
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(REMOTE_REFRESH_MS)
                if (_activeDevice.value == null && !PlaybackService.isRunning) continue
                runCatching { MyspotiRuntime.spotify.player.refresh() }
            }
        }
        scope.launch { api.player.queue.collect { q -> if (acceptsSessionUpdates()) applyQueue(q) } }
        scope.launch { api.library.changes.collect { refreshCurrentLiked() } }
        // T4: the player keeps the ad out of [api.player.state] on purpose (the last song stays
        // there, buffering); its own flag is collected here so the UI can say an ad is on.
        scope.launch { MyspotiRuntime.spotify.player.adPlaying.collect(::onAdPlaying) }
        scope.launch {
            MyspotiRuntime.spotify.player.refused.collect {
                playFallbackWithBitChord(app.myspoti.engine.R.string.play_refused)
            }
        }
        scope.launch {
            MyspotiRuntime.spotify.player.drmMissing.collect { missing ->
                if (missing) playFallbackWithBitChord(app.myspoti.engine.R.string.drm_missing)
            }
        }
        PlaybackService.controls = Controls
    }

    /** System controls (notification, headset, car) land here. */
    private object Controls : app.myspoti.host.android.PlaybackControls {
        override fun play() = SongPlayer.play()
        override fun pause() = SongPlayer.pause()
        override fun next() = SongPlayer.next()
        override fun previous() = SongPlayer.previous()
        override fun seekTo(ms: Long) = SongPlayer.seekTo(ms)
        override fun setLiked(liked: Boolean) = SongPlayer.setLiked(liked)
        override fun playFromMediaId(mediaId: String) = AutoBrowser.play(mediaId)
        override fun playFromSearch(query: String) { scope.launch { AutoBrowser.playFromSearch(query) } }
        override fun setRemoteVolume(volume: Int) = SongPlayer.setRemoteVolume(volume)
        override fun setShuffle(on: Boolean) = SongPlayer.setShuffle(on)
    }

    // ── Last track: shown at launch (mini player) before the Web Player reports ──

    private fun lastTrackPrefs() = Graph.app.getSharedPreferences("myspoti_last_track", Context.MODE_PRIVATE)
    private var savedLast = ""
    @Volatile private var resumeWhenReady = false

    private fun restoreLastTrack(state: CurrentSongState) {
        if (state.title.value.isNotBlank() || !acceptsSessionUpdates()) return
        val p = lastTrackPrefs()
        val uri = p.getString("uri", "").orEmpty()
        val title = p.getString("title", "").orEmpty()
        if (uri.isBlank() || title.isBlank()) return
        val id = trackIdOf(uri)
        currentTrackId = id
        durationMs = p.getLong("duration", 0L)
        positionMs = p.getLong("position", 0L)
        positionAt = SystemClock.elapsedRealtime()
        playing = false
        _nowPlaying.value = NowPlaying(uri = uri)
        state.updateSongState(
            coverUri = p.getString("cover", "").orEmpty(),
            title = title,
            singer = p.getString("singer", "").orEmpty(),
            playingState = false,
            songId = songIdFor(id, uri),
            songIndex = 0,
            album = p.getString("album", "").orEmpty(),
        )
        state.likeState.value = p.getBoolean("liked", false)
    }

    /** Saved on track change and on play/pause (not on every state). */
    private fun saveLastTrack(song: SongsModel, uri: String, liked: Boolean) {
        val key = "$uri|$playing|$liked"
        if (uri.isBlank() || key == savedLast) return
        savedLast = key
        lastTrackPrefs().edit()
            .putString("uri", uri).putString("title", song.title).putString("singer", song.singer)
            .putString("album", song.album).putString("cover", song.coverUri)
            .putLong("duration", durationMs).putLong("position", getCurrentPosition())
            .putBoolean("liked", liked)
            .apply()
    }

    private fun acceptsSessionUpdates() = Graph.app.getSharedPreferences("myspoti_prefs", Context.MODE_PRIVATE)
        .getBoolean("LoggedIn", false)

    /** Call on the main thread before navigating to logout. */
    fun clearSession() {
        main.removeCallbacksAndMessages(null)
        pendingTrackId = null
        pendingItemUri = null
        pendingUntil = 0L
        intentUri = ""; intentUntil = 0L
        wantPlayingUntil = 0L; wantPausedUntil = 0L
        stateSeen = false
        playing = false; bufferingState.value = false; adState.value = false; durationMs = 0L; positionMs = 0L
        currentTrackId = ""; currentContextUri = ""
        contextRegistry.clear(); contextNames.clear(); library.clear()
        synchronized(wantedSaved) { wantedSaved.clear() }
        _queue.value = EngineQueue(); apiQueue = null; _nowPlaying.value = NowPlaying()
        lastTrackPrefs().edit().clear().apply(); savedLast = ""; resumeWhenReady = false
        _activeDevice.value = null; _sleepEndsAt.value = null; sleepTrackId = null
        _video.value = VideoState(); videoFullscreen.value = false
        boundState?.let { state ->
            state.updateQueue(emptyList())
            state.updateSongState("", "", "", false, 0, 0, "")
            state.likeState.value = false
        }
    }

    private fun trackIdOf(uri: String) = uri.removePrefix(SPOTIFY_TRACK_PREFIX).takeIf { uri.startsWith(SPOTIFY_TRACK_PREFIX) }.orEmpty()

    private fun songIdFor(trackId: String, fallback: String) =
        (if (trackId.isNotBlank()) "track:$trackId" else "uri:$fallback").hashCode() and 0x7fffffff

    private fun songOf(n: app.myspoti.api.NowPlaying): SongsModel {
        val id = trackIdOf(n.uri)
        val artists = n.artists.joinToString(", ") { it.name }
        return SongsModel(
            id = songIdFor(id, n.uri),
            title = n.name,
            album = n.album?.name.orEmpty(),
            singer = artists,
            coverUri = n.imageUrl.orEmpty(),
            url = if (n.kind == ItemKind.EPISODE) "episode:" + n.uri.substringAfterLast(':') else buildSpotifyPlayQuery(id, n.name, artists),
            spotifyTrackId = id,
            explicit = n.explicit,
            durationMs = n.durationMs.toInt(),
            albumId = n.album?.uri?.substringAfterLast(':').orEmpty(),
        )
    }

    /** An ad break starts or ends: the notification, the widget and the screens follow (T4). */
    private fun onAdPlaying(on: Boolean) {
        if (adState.value == on) return
        adState.value = on
        adChangedAt = SystemClock.elapsedRealtime()
        pushNotification(null, boundState?.likeState?.value ?: false)
    }

    /** Notification, lock screen, Bluetooth and Android Auto. */
    private fun pushNotification(song: SongsModel?, liked: Boolean) {
        val st = boundState
        // T4: during an ad break the page reports no track (the song before it would sit there,
        // buffering), so the notification and the widget say an ad is on instead of that song.
        val ad = adState.value
        val title = if (ad) Graph.app.getString(app.myspoti.engine.R.string.ad_playing) else song?.title ?: st?.title?.value.orEmpty()
        val artist = if (ad) "" else song?.singer ?: st?.singer?.value.orEmpty()
        val cover = if (ad) null else song?.coverUri ?: st?.coverUri?.value
        PlaybackService.update(Graph.app, NowPlayingInfo(
            id = if (ad) "spotify:ad" else _nowPlaying.value.uri,
            title = title,
            artist = artist,
            album = if (ad) "" else song?.album ?: st?.album?.value.orEmpty(),
            coverUrl = cover,
            durationMs = if (ad) 0L else getDuration(),
            positionMs = if (ad) 0L else getCurrentPosition(),
            playing = isPlaying() && !ad,
            buffering = isBuffering && !ad,
            liked = !ad && liked,
            shuffle = st?.shuffle?.value == true,
        ))
        com.music.spotui.widget.NowPlayingWidget.show(Graph.app,
            title = title,
            artist = artist,
            coverUrl = cover,
            playing = isPlaying() && !ad)
    }

    /** The autoplay item already paused on, so it is paused once, not on every state. */
    private var autoplayHandledUri = ""

    private fun applyState(s: PlayerState?) {
        if (s == null) return
        stateSeen = true
        if (LocalPlayer.active.value && engineWhileLocal(s)) return
        if (resumeWhenReady) {
            resumeWhenReady = false
            // The Web Player restored the last session paused: play what was tapped.
            if (s.isPaused) transport { api.player.resume() }
        }
        val item = s.item
        val uri = item?.uri.orEmpty()
        val id = trackIdOf(uri)
        val pending = pendingTrackId
        if (pending != null) {
            // Rapid A -> B -> C picks can report B while C is pending: keep C until it shows up.
            if (id == pending || pendingItemUri == uri || SystemClock.elapsedRealtime() > pendingUntil) {
                pendingTrackId = null
                pendingItemUri = null
            } else return
        }
        val wasPlaying = playing
        val wasBuffering = isBuffering
        val predicted = getCurrentPosition()
        bufferingState.value = s.isBuffering
        playing = resolvePlaying(s.isPaused)
        SpeakerKeepAlive.set(playing && _activeDevice.value == null)
        if (item != null && item.uri != _nowPlaying.value.uri) durationOfPrevious = durationMs
        durationMs = item?.durationMs ?: 0L
        val reported = s.positionAt(System.currentTimeMillis())
        // Just after a seek the page can still report where it was (it is fetching the new spot):
        // the bar stays where the user put it, and only a report that agrees with it ends the hold.
        val holdingSeek = seekHeldUntil > SystemClock.elapsedRealtime() && uri == seekHeldUri
        if (holdingSeek && kotlin.math.abs(reported - predicted) < SEEK_MATCH_MS) seekHeldUntil = 0L
        else if (!holdingSeek) seekHeldUntil = 0L
        // Keep the running clock when the player only nudges it (< 1 s).
        if (holdingSeek && seekHeldUntil != 0L) {
            // Ignored: a report from before the seek.
        } else if (!(wasPlaying && playing && !wasBuffering && !isBuffering && kotlin.math.abs(reported - predicted) < 1000)) {
            positionMs = reported
            positionAt = SystemClock.elapsedRealtime()
        }
        checkUnaskedPause(s)
        val trackChanged = uri != _nowPlaying.value.uri
        if (trackChanged && item != null) guardOffList(trackIdOf(_nowPlaying.value.uri), s, predicted)
        // Autoplay off: stop once, when the player moves on to a track it picked itself.
        // Tracks only: this is the music setting (similar songs). An episode the page rolls on
        // to after the previous one belongs to the show, not to that recommendation autoplay —
        // pausing it there is how a podcast "stopped by itself" (B11).
        if (item != null && item.provider == "autoplay" && uri.startsWith(SPOTIFY_TRACK_PREFIX) &&
            uri != autoplayHandledUri && !com.music.spotui.data.preferences.AutoplayPref.on) {
            autoplayHandledUri = uri
            if (!s.isPaused) pauseSilently()
        }
        currentContextUri = s.contextUri.orEmpty()
        if (item != null) { checkEndOfTrackTimer(id); currentTrackId = id }
        _nowPlaying.value = NowPlaying(
            contextUri = s.contextUri.orEmpty(),
            contextName = s.contextName.orEmpty(),
            provider = "",
            uri = uri,
            explicit = item?.explicit == true,
            albumUri = item?.album?.uri.orEmpty(),
            prev = s.previous?.let(::songOf),
            next = s.next?.let(::songOf),
        )
        val state = boundState ?: return
        state.shuffle.value = s.shuffle
        // The page reports a speed other than 1 only for episodes: music stays at 1.
        _speed.value = s.speed.takeIf { it > 0.0 } ?: 1.0
        _repeatMode.value = s.repeat.ordinal
        state.repeat.value = s.repeat != Repeat.OFF
        if (item == null) {
            state.updatePlayingState(playing)
            pushNotification(null, state.likeState.value)
            return
        }
        val liked = likedFor(uri, library[uri] ?: false)
        state.likeState.value = liked
        val song = songOf(item)
        state.updateSongState(
            coverUri = song.coverUri,
            title = song.title,
            singer = song.singer,
            playingState = playing,
            songId = song.id,
            songIndex = state.queue.value.indexOfFirst { it.id == song.id }.coerceAtLeast(0),
            album = song.album,
        )
        pushNotification(song, liked)
        saveLastTrack(song, uri, liked)
        trackListen(uri, song, com.music.spotui.data.local.ListenHistory.Source.SPOTIFY, playing)
        if (trackChanged) {
            refreshCurrentLiked()
            refreshDevice()
        }
        val mv = com.music.spotui.video.MusicVideoController
        mv.onAudioBuffering(isBuffering, song.spotifyTrackId)
        // Clip lookup only where it can pay off: video wanted, or the player screen
        // is up (toggle then is instant). Looking up every track by default cost
        // searches and full-audio alignment downloads for users who never watch.
        if (!isBuffering && playing && mv.inForeground && (mv.wantVideo || mv.hasPlayerScreen) && song.spotifyTrackId.isNotBlank())
            com.music.spotui.video.MusicVideoController.prepare(song.spotifyTrackId, song.title, song.singer, durationMs)
        if (!isBuffering && playing && mv.inForeground && app.myspoti.power.EnergySettings.state.value.policy.allowBackgroundLookups) {
            com.music.spotui.data.api.LyricsApi.prefetch(lyricsTrack(song))
            _nowPlaying.value.next?.let { com.music.spotui.data.api.LyricsApi.prefetch(lyricsTrack(it)) }
        }
    }

    private fun refreshCurrentLiked() {
        val uri = _nowPlaying.value.uri.takeIf { it.startsWith(SPOTIFY_TRACK_PREFIX) || it.startsWith("spotify:episode:") } ?: return
        scope.launch {
            // Through the shared, cached request path: a state Spotify confirmed less than
            // [SAVED_FRESH_MS] ago is not asked for again (its row asked for it already).
            libraryContains(listOf(uri))
            library[uri]?.let { onLibraryItem(uri, it) }
        }
    }

    /** Back from the local player: the Spotify queue again. */
    fun restoreEngineQueue() = main.post { _queue.value = EngineQueue(); applyQueue(apiQueue) }

    private fun applyQueue(q: app.myspoti.api.Queue?) {
        apiQueue = q
        // While a downloaded or local file plays, the queue shown is the local player's.
        if (q == null || LocalPlayer.active.value) return
        fun items(list: List<app.myspoti.api.NowPlaying>) = list
            .filter { it.uri.startsWith("spotify:track:") || it.uri.startsWith("spotify:episode:") }
            .map { QueueItem(songOf(it), it.uri, it.uid.orEmpty(), "") }
        _queue.value = EngineQueue(
            current = q.current?.let(::songOf),
            queued = items(q.queued),
            nextUp = items(q.nextUp),
        )
    }

    // ── Listen history (in-app recap) ──
    private var listenKey = ""
    private var listenSong: SongsModel? = null
    private var listenSource = com.music.spotui.data.local.ListenHistory.Source.SPOTIFY
    private var listenPlayedMs = 0L
    private var listenTickAt = 0L
    private var listenWasPlaying = false

    /** Adds the time played since the last call; a new [key] closes the previous listen. */
    private fun trackListen(key: String, song: SongsModel?, source: com.music.spotui.data.local.ListenHistory.Source, isPlaying: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (listenWasPlaying && listenTickAt > 0) listenPlayedMs += now - listenTickAt
        if (key != listenKey) {
            listenSong?.let { s ->
                com.music.spotui.data.local.ListenHistory.record(com.music.spotui.data.local.ListenHistory.Listen(
                    System.currentTimeMillis(), listenKey, s.title, s.singer, s.album, s.coverUri, listenPlayedMs, listenSource,
                ))
            }
            listenKey = key; listenSong = song; listenSource = source; listenPlayedMs = 0
        }
        listenTickAt = now
        listenWasPlaying = isPlaying
    }

    // ── Commands ──

    /** Runs an API call off the caller, logging failures instead of crashing the UI. */
    private fun command(block: suspend () -> Unit) {
        scope.launch {
            runCatching { block() }.onFailure { Log.w(TAG, "command failed: ${it.message}") }
        }
    }

    private val transportLock = kotlinx.coroutines.sync.Mutex()
    private val transportGen = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Play, pause, skip: sent one at a time and only the newest one counts. Taps sent all
     * at once raced in the Web Player (a skip and a play crossing, a player stuck on one
     * song until restarted); one still waiting when a newer one comes is dropped.
     */
    /** [pullBack]: playback taken by another device comes back here first (not for a pause). */
    /**
     * [waitReady]: wait for the page when it is loading. Skips do not once a state was seen:
     * the player keeps them for after the reload (the song the taps point at plays then).
     */
    private fun transport(pullBack: Boolean = true, waitReady: Boolean = true, block: suspend (isLatest: () -> Boolean) -> Unit) {
        val gen = transportGen.incrementAndGet()
        scope.launch {
            transportLock.withLock {
                if (gen != transportGen.get()) return@withLock
                // A tap while the page loads (cold start, a reload): sent once it is there,
                // instead of failing at once with "not ready".
                if (waitReady && !api.ready.value && kotlinx.coroutines.withTimeoutOrNull(READY_WAIT_MS) { api.ready.first { it } } == null) {
                    Log.w(TAG, "transport dropped: the player page is not ready")
                    return@withLock
                }
                if (gen != transportGen.get()) return@withLock
                if (pullBack && api.ready.value) takeBackPlayback()
                // A cancellation of the caller is never swallowed (it must unwind); only the
                // transport's own timeout and a real failure are logged here.
                try {
                    kotlinx.coroutines.withTimeout(TRANSPORT_TIMEOUT_MS) { block { gen == transportGen.get() } }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    Log.w(TAG, "transport timed out after ${TRANSPORT_TIMEOUT_MS} ms")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "transport failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Plays [itemUri], then checks that the page really moved to it; a play the page lost
     * (busy, reloading) is sent once more instead of leaving the old song playing.
     */
    private suspend fun playChecked(itemUri: String, isLatest: () -> Boolean, play: suspend () -> Unit) {
        play()
        repeat(2) { attempt ->
            val moved = kotlinx.coroutines.withTimeoutOrNull(PLAY_CHECK_MS) {
                api.player.state.first { it?.item?.uri == itemUri || !isLatest() }
            }
            if (moved != null || !isLatest()) return
            if (attempt == 0) { Log.w(TAG, "play of $itemUri not taken: sent again"); play() }
        }
    }

    /** Remember the Spotify context the given play keys belong to. */
    fun registerContext(urls: List<String>, contextUri: String) {
        urls.forEach { contextRegistry[it] = contextUri }
    }

    // Names of the lists playback started from, as the app's own pages name them. Spotify's
    // state carries a context label, but it comes back blank for some lists, and the player
    // then showed the album name instead of the playlist's (B26). A context the page does not
    // name is shown with the name the app played it from.
    private val contextNames = ConcurrentHashMap<String, String>()

    /** [name] of the list at [contextUri], for the player header and the queue sheet. */
    fun registerContextName(contextUri: String, name: String) {
        if (contextUri.isNotBlank() && name.isNotBlank()) contextNames[contextUri] = name
    }

    /** The app's name for [contextUri], "" when the app never played from it (B26). */
    fun knownContextName(contextUri: String): String = contextNames[contextUri].orEmpty()

    /** Liked Songs plays as its own context: Spotify maps it to the account's liked list. */
    fun registerLikedSongs(urls: List<String>) = registerContext(urls, LIKED_CONTEXT)

    private fun markPending(trackId: String, itemUri: String? = trackId.takeIf { it.isNotBlank() }?.let { SPOTIFY_TRACK_PREFIX + it }) {
        pendingItemUri = itemUri
        bufferingState.value = true
        itemUri?.let { boundState?.likeState?.value = library[it] ?: false }
        intendPlaying()
        pendingTrackId = trackId
        pendingUntil = SystemClock.elapsedRealtime() + PENDING_MS
        playing = true
        positionMs = 0
        positionAt = SystemClock.elapsedRealtime()
    }

    @Volatile private var lastRequestedSongKey: String = ""
    @Volatile private var lastRequestedContextUri: String = ""
    @Volatile private var fallbackInFlightTrackId: String = ""

    /**
     * Play [song] (a play key "spotify:track:<id>|<text>" or "episode:<id>"). [contextUri] is
     * the list it was picked from; when null, the last list that registered this track is used.
     */
    /** [order]: the context's track uris in the order to play them (a sorted playlist). */
    /**
     * [standalone]: play the track on its own (a search result), like Spotify does: no list it was
     * once seen in, so Spotify's autoplay picks similar songs after it instead of that playlist.
     */
    fun playSong(song: String, context: Context? = null, contextUri: String? = null, order: List<String>? = null, positionMs: Long? = null, standalone: Boolean = false) {
        val appCtx = Graph.app
        val episodeId = song.removePrefix("episode:").takeIf { song.startsWith("episode:") }
        val trackId = episodeId ?: spotifyTrackIdForPlayback(song) ?: return
        val itemUri = if (episodeId != null) "spotify:episode:$episodeId" else SPOTIFY_TRACK_PREFIX + trackId
        if (episodeId == null) { wantedTrackId = trackId; wantedContext = contextUri.orEmpty(); wantedAt = SystemClock.elapsedRealtime() }

        val isOffline = !com.music.spotui.data.NetProbe.online(appCtx) || com.music.spotui.data.DataSaver.active
        val offlineTrack = if (episodeId == null) com.music.spotui.data.offline.OfflineStore.tracks[trackId] else null
        val cachedTrack = if (episodeId == null) com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks[trackId] else null

        // Streams first: a saved copy plays only with no internet (or Data Saver on). Reported:
        // saved songs played from the phone even on a good connection, at lower quality.
        if (isOffline || ((preferSaved || adFree) && episodeId == null && (offlineTrack != null || cachedTrack != null))) {
            val primaryLocal = offlineTrack?.let(com.music.spotui.data.offline.OfflineStore::toLocalTrack)
                ?: cachedTrack?.let(com.music.spotui.data.cache.PlaybackCacheStore::toLocalTrack)

            if (primaryLocal != null) {
                val localQueue = mutableListOf(primaryLocal)
                // Online with "Play saved songs first": one song at a time, so the list keeps its
                // order (each next song saved plays from the phone, the others stream).
                if (isOffline) order?.forEach { uri ->
                    val id = uri.removePrefix("spotify:track:")
                    if (id != trackId) {
                        val off = com.music.spotui.data.offline.OfflineStore.tracks[id]?.let(com.music.spotui.data.offline.OfflineStore::toLocalTrack)
                        val cac = com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks[id]?.let(com.music.spotui.data.cache.PlaybackCacheStore::toLocalTrack)
                        val loc = off ?: cac
                        if (loc != null) localQueue.add(loc)
                    }
                }
                val ctx = contextUri ?: (if (standalone) null else contextRegistry[song]) ?: ""
                val ctxName = knownContextName(ctx).ifBlank { context?.let { "Cache / Local" } }
                currentTrackId = trackId
                offlineFallback = isOffline
                if (Looper.myLooper() == Looper.getMainLooper()) LocalPlayer.play(localQueue, 0, context = ctxName, contextUri = ctx, fallback = true) else main.post { LocalPlayer.play(localQueue, 0, context = ctxName, contextUri = ctx, fallback = true) }
                return
            } else if (isOffline) {
                main.post {
                    android.widget.Toast.makeText(appCtx, app.myspoti.engine.R.string.data_saver_blocked, android.widget.Toast.LENGTH_SHORT).show()
                }
                return
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) LocalPlayer.stop("a song played on Spotify") else main.post { LocalPlayer.stop("a song played on Spotify") }
        val ctx = contextUri ?: if (standalone) null else contextRegistry[song]
        userWantsPlaying = true
        userMovedAt = SystemClock.elapsedRealtime()
        // "Next" taps of a burst still waiting to be sent: the pick replaces them (they used to
        // land after it and skip away from the song just chosen).
        main.removeCallbacks(sendSkips)
        pendingSkips = 0
        burstAt = 0L
        lastRequestedSongKey = song
        lastRequestedContextUri = ctx.orEmpty()
        markPending(if (episodeId != null) "" else trackId, itemUri)
        if (episodeId == null && MyspotiRuntime.isStarted && MyspotiRuntime.spotify.player.drmMissing.value) {
            playFallbackWithBitChord(app.myspoti.engine.R.string.drm_missing, explicitTrackId = trackId)
            return
        }
        if (adFree && episodeId == null) main.post {
            val l = adFreeList(); keepAheadAdFree(l, l.indexOfFirst { it.spotifyTrackId == trackId })
        }
        // No ads mode: a song not saved streams from YouTube Music; Spotify's player stays paused.
        if (adFree && episodeId == null) {
            if (MyspotiRuntime.isStarted) command { api.player.pause() }
            bufferingState.value = true
            scope.launch {
                val meta = runCatching { api.catalog.track(itemUri) }.getOrNull()
                main.post {
                    app.myspoti.host.android.Logbook.log("no ads mode: ${meta?.name ?: trackId} from YouTube Music")
                    playFallbackWithBitChord(app.myspoti.engine.R.string.play_refused, explicitTrackId = trackId, meta = meta)
                }
            }
            return
        }
        transport { isLatest ->
            playChecked(itemUri, isLatest) {
                if (ctx != null) api.player.play(ctx, trackUri = itemUri, positionMs = positionMs, order = order?.takeIf { ctx == contextUri })
                else api.player.play(itemUri)
            }
        }
    }

    /**
     * When Spotify's Web Player refuses playback (402 country/license restriction on Free accounts)
     * or Widevine DRM is unavailable on the device, automatically fall back to Spotifock's
     * BitChord audio engine ([OfflineStore] / [com.music.spotui.data.offline.OfflineDownloader.fetchFallbackAudioFile])
     * and play via [LocalPlayer] so the user's song still plays seamlessly.
     */
    /** A direct audio stream of the song on YouTube Music (best M4A / Opus), or null. */
    private suspend fun streamFallback(title: String, artist: String, durMs: Long): String? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val hit = com.music.spotui.video.YouTubeSource.findSong(title, artist, durMs)
                    ?: com.music.spotui.video.YouTubeSource.findAudio(title, artist, durMs)
                    ?: return@runCatching null
                com.music.spotui.video.YouTubeSource.info(hit.url).audioStreams
                    .filter { it.format == org.schabi.newpipe.extractor.MediaFormat.M4A || it.format == org.schabi.newpipe.extractor.MediaFormat.WEBMA_OPUS }
                    .sortedWith(compareBy({ if (it.format == org.schabi.newpipe.extractor.MediaFormat.M4A) 0 else 1 }, { -it.averageBitrate }))
                    .firstOrNull()?.content
            }.onFailure { Log.w(TAG, "fallback stream not found: ${it.message}") }.getOrNull()
        }

    private fun playFallbackWithBitChord(fallbackToastRes: Int, explicitTrackId: String? = null, meta: app.myspoti.api.Track? = null) {
        val st = boundState
        val trackId = (explicitTrackId ?: pendingTrackId ?: currentTrackId.takeIf { it.isNotBlank() }
            ?: spotifyTrackIdForPlayback(lastRequestedSongKey)).orEmpty()
        val matchedSong = st?.queue?.value?.firstOrNull {
            (trackId.isNotBlank() && it.spotifyTrackId == trackId) ||
                (st.songId.value != 0 && it.id == st.songId.value)
        }
        val queryHint = lastRequestedSongKey.substringAfter('|', "").trim()
        val title = meta?.name?.takeIf { it.isNotBlank() }
            ?: matchedSong?.title?.takeIf { it.isNotBlank() }
            ?: st?.title?.value?.takeIf { it.isNotBlank() }
            ?: queryHint
        val singer = meta?.artists?.joinToString(", ") { it.name }?.takeIf { it.isNotBlank() }
            ?: matchedSong?.singer?.takeIf { it.isNotBlank() }
            ?: st?.singer?.value.orEmpty()
        val album = meta?.album?.name?.takeIf { it.isNotBlank() } ?: matchedSong?.album?.takeIf { it.isNotBlank() }
            ?: st?.album?.value.orEmpty()
        val coverUri = meta?.album?.images?.maxByOrNull { it.width ?: 0 }?.url?.takeIf { it.isNotBlank() }
            ?: matchedSong?.coverUri?.takeIf { it.isNotBlank() }
            ?: st?.coverUri?.value.orEmpty()
        val durMs = (meta?.durationMs?.takeIf { it > 0L } ?: matchedSong?.durationMs?.toLong()?.takeIf { it > 0L } ?: durationMs).coerceAtLeast(0L)
        if (trackId.isBlank() && title.isBlank()) {
            main.post {
                android.widget.Toast.makeText(Graph.app, fallbackToastRes, android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        val dedupKey = trackId.ifBlank { title }
        if (fallbackInFlightTrackId == dedupKey) return
        fallbackInFlightTrackId = dedupKey
        bufferingState.value = true
        scope.launch {
            try {
                val dl = if (trackId.isNotBlank()) com.music.spotui.data.offline.OfflineStore.tracks[trackId] else null
                val cached = if (trackId.isNotBlank()) com.music.spotui.data.cache.PlaybackCacheStore.cachedTracks[trackId] else null
                val localTrack = if (dl != null) {
                    com.music.spotui.data.offline.OfflineStore.toLocalTrack(dl)
                } else if (cached != null && com.music.spotui.data.cache.PlaybackCacheStore.isCached(trackId)) {
                    com.music.spotui.data.cache.PlaybackCacheStore.toLocalTrack(cached)
                } else (if (com.music.spotui.data.NetProbe.online()) streamFallback(title, singer, durMs) else null)?.let { url ->
                    // Played while it streams: the song starts in a second or two instead of
                    // waiting for the whole file (what made the fallback feel stuck).
                    app.myspoti.host.android.Logbook.log("fallback: streaming $title from YouTube Music")
                    com.music.spotui.data.local.LocalTrack(
                        id = com.music.spotui.data.offline.OfflineStore.localIdOf(dedupKey),
                        uri = android.net.Uri.parse(url),
                        title = title,
                        artist = singer,
                        album = album,
                        durationMs = durMs,
                        artUri = android.net.Uri.parse(coverUri),
                    )
                } ?: if (!com.music.spotui.data.NetProbe.online()) null else run {
                    val file = com.music.spotui.data.offline.OfflineDownloader.fetchFallbackAudioFile(
                        trackId = dedupKey,
                        title = title,
                        artist = singer,
                        durationMs = durMs,
                    )
                    file?.let {
                        com.music.spotui.data.local.LocalTrack(
                            id = com.music.spotui.data.offline.OfflineStore.localIdOf(dedupKey),
                            uri = android.net.Uri.fromFile(it),
                            title = title,
                            artist = singer,
                            album = album,
                            durationMs = durMs,
                            artUri = android.net.Uri.parse(coverUri),
                        )
                    }
                }
                main.post {
                    fallbackInFlightTrackId = ""
                    if (localTrack != null) {
                        val ctxUri = lastRequestedContextUri.ifBlank { currentContextUri }
                        val ctxName = knownContextName(ctxUri).ifBlank { album.ifBlank { "Spotifock" } }
                        currentTrackId = trackId
                        LocalPlayer.play(
                            list = listOf(localTrack),
                            index = 0,
                            shuffle = st?.shuffle?.value == true,
                            context = ctxName,
                            contextUri = ctxUri,
                            fallback = true,
                        )
                    } else {
                        bufferingState.value = false
                        // No ads mode: a song YouTube Music does not have is passed over, not a stop.
                        if (adFree && userWantsPlaying && com.music.spotui.data.NetProbe.online()) {
                            app.myspoti.host.android.Logbook.log("no ads mode: $title not found on YouTube Music, next song")
                            currentTrackId = trackId
                            advanceFallbackQueue(1)
                            return@post
                        }
                        playing = false
                        st?.updatePlayingState(false)
                        android.widget.Toast.makeText(Graph.app, fallbackToastRes, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "BitChord fallback failed: ${e.message}")
                main.post {
                    fallbackInFlightTrackId = ""
                    bufferingState.value = false
                    playing = false
                    st?.updatePlayingState(false)
                    android.widget.Toast.makeText(Graph.app, fallbackToastRes, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Advances to the next/previous track in [boundState]'s queue when playing in BitChord fallback mode. */
    // ── No ads mode: what plays after the list (Spotify's autoplay is not there to do it) ──
    private val autoplay = mutableListOf<com.music.spotui.data.entity.SongsModel>()
    private var autoplayFor = ""
    @Volatile private var autoplayFetching = false

    /** The list played from (the screen's list), then the songs added after it. */
    private fun adFreeList(): List<com.music.spotui.data.entity.SongsModel> {
        val ctx = currentContextUri
        if (ctx != autoplayFor) { autoplay.clear(); autoplayFor = ctx }
        val seen = HashSet<String>()
        return (boundState?.queue?.value.orEmpty() + autoplay).filter { it.spotifyTrackId.isNotBlank() && seen.add(it.spotifyTrackId) }
    }

    /**
     * Keeps about an hour ahead of [at] ready: those songs saved on the phone now, and, near the
     * list's end, songs like the last ones added after it (fetched in the background).
     */
    private fun keepAheadAdFree(list: List<com.music.spotui.data.entity.SongsModel>, at: Int) {
        if (!adFree) return
        val ahead = mutableListOf<com.music.spotui.data.entity.SongsModel>()
        var ms = 0L
        for (s in list.drop((at + 1).coerceAtLeast(0))) {
            if (com.music.spotui.data.BlockList.blocks(s.spotifyTrackId, s.singer)) continue
            ahead += s; ms += s.durationMs.toLong().coerceAtLeast(180_000L)
            if (ms >= 75 * 60_000L) break
        }
        if (ahead.isNotEmpty()) runCatching { com.music.spotui.data.cache.PlaybackCacheManager.preloadTracks(ahead) }
        val left = list.size - (at + 1)
        if (left < 15 && !autoplayFetching) {
            autoplayFetching = true
            scope.launch {
                try { fetchAutoplay(list) } finally { autoplayFetching = false }
                // The new songs saved ahead too.
                val all = adFreeList()
                keepAheadAdFree(all, all.indexOfFirst { it.spotifyTrackId == currentTrackId })
            }
        }
    }

    /** Songs like the list's last few, not already in it nor on the don't-play list (about 2 hours). */
    private suspend fun fetchAutoplay(list: List<com.music.spotui.data.entity.SongsModel>) {
        val have = list.map { it.spotifyTrackId }.toHashSet()
        val seeds = list.takeLast(10).map { it.spotifyTrackId }.filter { it.isNotBlank() }.shuffled().take(5)
        if (seeds.isEmpty()) return
        val got = seeds.flatMap { seed -> runCatching { Graph.repository.provideRecommendations(listOf(seed)) }.getOrDefault(emptyList()) }
            .filter { it.spotifyTrackId.isNotBlank() && it.spotifyTrackId !in have && !com.music.spotui.data.BlockList.blocks(it.spotifyTrackId, it.singer) }
            .distinctBy { it.spotifyTrackId }.shuffled().take(40)
        if (got.isEmpty()) return
        main.post { autoplay += got.filter { g -> autoplay.none { it.spotifyTrackId == g.spotifyTrackId } } }
        app.myspoti.host.android.Logbook.log("no ads mode: ${got.size} songs like this list added after it")
    }

    fun advanceFallbackQueue(delta: Int) {
        // Reported: in No ads mode, the list started again from the top at its end. The list goes
        // on with songs like it (as Spotify's autoplay would), and the hour ahead is kept saved.
        if (adFree && !offlineFallback && com.music.spotui.data.NetProbe.online()) {
            val list = adFreeList()
            val at = list.indexOfFirst { it.spotifyTrackId == currentTrackId }
            var i = if (at >= 0) at + delta else if (delta >= 0) 0 else -1
            while (i in list.indices && com.music.spotui.data.BlockList.blocks(list[i].spotifyTrackId, list[i].singer)) i += if (delta >= 0) 1 else -1
            val target = list.getOrNull(i)
            if (target != null) {
                keepAheadAdFree(list, i)
                playSong(SPOTIFY_TRACK_PREFIX + target.spotifyTrackId, contextUri = currentContextUri.ifBlank { null })
                return
            }
            if (delta >= 0) {
                // The end of the list and nothing added yet: fetched now, then played.
                scope.launch {
                    fetchAutoplay(list)
                    main.post {
                        val more = adFreeList()
                        val next = more.getOrNull(list.size)
                        if (next != null) { keepAheadAdFree(more, list.size); playSong(SPOTIFY_TRACK_PREFIX + next.spotifyTrackId, contextUri = currentContextUri.ifBlank { null }) }
                        else LocalPlayer.stop("the end of the list, nothing like it found")
                    }
                }
                return
            }
            if (LocalPlayer.active.value) LocalPlayer.seekTo(0)
            return
        }
        if ((preferSaved || adFree) && !offlineFallback && com.music.spotui.data.NetProbe.online()) {
            // No ads mode: Spotify never played the list, so its order is the list's own.
            val listed = lastRequestedContextUri.takeIf { adFree && it.isNotBlank() }
                ?.let { c -> QueuePreloader.playlistIds(c)?.takeIf { currentTrackId in it } }
            val plan = listed ?: QueuePreloader.plan
            val at = plan.indexOf(currentTrackId)
            // Past songs on the don't-play list.
            var i = if (at >= 0) at + delta else -1
            while (i in plan.indices && com.music.spotui.data.BlockList.songBlocked(plan[i])) i += if (delta >= 0) 1 else -1
            val target = plan.getOrNull(i)
            if (target != null) {
                playSong(SPOTIFY_TRACK_PREFIX + target, contextUri = currentContextUri.ifBlank { null })
                return
            }
        }
        val st = boundState ?: return
        val q = st.queue.value
        if (q.isEmpty()) return
        val curIdx = q.indexOfFirst {
            (currentTrackId.isNotBlank() && it.spotifyTrackId == currentTrackId) ||
                it.title.equals(st.title.value, ignoreCase = true)
        }.let { if (it >= 0) it else st.songIndex.value.coerceIn(0, q.lastIndex) }
        val nextIdx = (curIdx + delta).mod(q.size)
        val nextSong = q[nextIdx]
        st.updateSongState(
            coverUri = nextSong.coverUri,
            title = nextSong.title,
            singer = nextSong.singer,
            playingState = true,
            songId = nextSong.id,
            songIndex = nextIdx,
            album = nextSong.album,
        )
        durationMs = nextSong.durationMs.toLong()
        lastRequestedSongKey = nextSong.url
        val tId = nextSong.spotifyTrackId.ifBlank { spotifyTrackIdForPlayback(nextSong.url).orEmpty() }
        currentTrackId = tId
        // Reported: offline for a few minutes, then an hour of YouTube Music songs (with silences)
        // though the signal was back: the list went on there for good. Online again, it streams.
        if ((offlineFallback || preferSaved) && tId.isNotBlank() && com.music.spotui.data.NetProbe.online()) {
            app.myspoti.host.android.Logbook.log("signal back: ${nextSong.title} streams from Spotify again")
            offlineFallback = false
            playSong(SPOTIFY_TRACK_PREFIX + tId, contextUri = currentContextUri.ifBlank { null })
            return
        }
        playFallbackWithBitChord(app.myspoti.engine.R.string.play_refused, explicitTrackId = tId.ifBlank { null })
    }

    fun play() {
        if (LocalPlayer.active.value) { Haptics.click(); LocalPlayer.resume(); return }
        // No internet: Spotify cannot resume. The song goes on from the phone when it is saved
        // there (where it was), else the next saved one.
        if (!com.music.spotui.data.NetProbe.online() && skipOffline(0)) return
        Haptics.click(); intendPlaying(); playing = true; positionAt = SystemClock.elapsedRealtime()
        // Tapped on the restored mini player while the Web Player is still loading.
        if (!stateSeen) resumeWhenReady = true
        val uri = _nowPlaying.value.uri
        transport { api.player.resume() }
        // An episode ignored by a plain resume (the page's element stays paused, which is what
        // "the podcast stopped and the play button does nothing" was — B11) is asked for again
        // by its uri, where it was. Music keeps the plain resume: it never showed that.
        if (!uri.startsWith("spotify:episode:")) return
        scope.launch {
            kotlinx.coroutines.delay(EPISODE_RESUME_CHECK_MS)
            if (!playing || LocalPlayer.active.value) return@launch
            val s = api.player.state.value
            if (s?.item?.uri == uri && s.isPaused) {
                Log.i(TAG, "episode resume not taken: playing $uri again")
                runCatching { api.player.play(uri, positionMs = getCurrentPosition()) }
            }
        }
    }

    fun pause() { Haptics.click(); pauseSilently() }

    /**
     * Whether [trackId] is the song playing now (by its Spotify id, not the list position the
     * screens used to compare, which marked nothing in search results). Read in composition, so
     * a row turns green as soon as the song starts.
     */
    fun isNowPlaying(trackId: String): Boolean {
        if (trackId.isBlank()) return false
        val uri = _nowPlaying.value.uri
        return (if (uri.isNotBlank()) uri == SPOTIFY_TRACK_PREFIX + trackId else currentTrackId == trackId) ||
            _queue.value.current?.spotifyTrackId == trackId
    }

    /**
     * The ids the song playing goes by: the one the player reports and the one its list has.
     * Spotify often plays another copy of a listed song (a relinked id: same song, another
     * release or market), so the two differ (seen: In The Fire, two ids at once).
     */
    /** Whether music plays from the list [contextUri] now (a playlist, album, Liked Songs): it shows in green. */
    fun isPlayingFrom(contextUri: String): Boolean {
        if (contextUri.isBlank()) return false
        val ctx = if (LocalPlayer.active.value) LocalPlayer.contextUri.ifBlank { _nowPlaying.value.contextUri } else _nowPlaying.value.contextUri
        if (ctx.isBlank()) return false
        if (ctx == contextUri) return true
        // Liked Songs: the page calls it "spotify:user:<id>:collection", the app's entry "liked".
        return contextUri == "liked" && ctx.contains(":collection")
    }

    fun isNowPlaying(trackId: String, title: String, artist: String): Boolean {
        if (isNowPlaying(trackId)) return true
        val st = boundState ?: return false
        val t = st.title.value
        if (t.isBlank() || !t.equals(title, ignoreCase = true)) return false
        val a = st.singer.value
        return a.isBlank() || artist.isBlank() || a.split(", ").any { artist.contains(it, ignoreCase = true) }
    }

    private fun currentIds(): Set<String> =
        setOfNotNull(currentTrackId.takeIf { it.isNotBlank() }, _queue.value.current?.spotifyTrackId?.takeIf { it.isNotBlank() })

    private fun pauseSilently() {
        if (LocalPlayer.active.value) { LocalPlayer.pause(); return }
        intendPaused()
        positionMs = getCurrentPosition(); positionAt = SystemClock.elapsedRealtime(); playing = false
        transport(pullBack = false) { api.player.pause() }
    }

    fun stop() = pause()
    fun next() {
        Log.d(TAG, "next tapped")
        Haptics.click()
        if (LocalPlayer.active.value) { LocalPlayer.next(); return }
        // No signal: Spotify cannot take the skip. The next song saved on the phone plays instead.
        if (!com.music.spotui.data.NetProbe.online() && skipOffline(1)) return
        intendPlaying()
        // The first tap skips at once. Taps that follow it within SKIP_BURST_MS become one
        // jump to the song they add up to: a burst of "next" commands left the Web Player out
        // of step (state conflicts, then a player stuck until reloaded).
        val now = SystemClock.elapsedRealtime()
        if (now - burstAt > SKIP_BURST_MS) {
            burstAt = now
            burstUpcoming = apiQueue?.let { it.queued + it.nextUp }.orEmpty()
            burstTaps = 1
            pendingSkips = 0
            transport(waitReady = !stateSeen) { api.player.next() }
            return
        }
        burstAt = now
        burstTaps++
        pendingSkips++
        main.removeCallbacks(sendSkips)
        main.postDelayed(sendSkips, SKIP_BURST_MS)
    }

    /** When the last "next" tap came, the queue as it was at the first one, and the taps since. */
    private var burstAt = 0L
    private var burstUpcoming: List<app.myspoti.api.NowPlaying> = emptyList()
    private var burstTaps = 0
    private var pendingSkips = 0
    private val sendSkips = Runnable {
        if (pendingSkips <= 0) return@Runnable
        pendingSkips = 0
        // The song [burstTaps] after the one playing at the first tap.
        val target = burstUpcoming.getOrNull(burstTaps - 1)
        transport(waitReady = !stateSeen) { if (target == null) api.player.next() else api.player.skipTo(target) }
    }
    fun previous() { Haptics.click(); if (LocalPlayer.active.value) { LocalPlayer.previous(); return }
        if (!com.music.spotui.data.NetProbe.online() && skipOffline(-1)) return
        intendPlaying(); transport(waitReady = !stateSeen) { api.player.previous() } }

    /** Tracks shufflePlay plays without a context: the first one, plus up to 49 queued. */
    private const val SHUFFLE_QUEUE_MAX = 50
    /** After pulling playback back, the page needs a moment before it takes commands. */
    private const val PULL_BACK_SETTLE_MS = 600L
    private const val PULL_BACK_WAIT_MS = 6_000L
    private const val DEVICES_WAIT_MS = 2_000L

    /**
     * How long the device list read by [takeBackPlayback] is trusted. Long enough that a burst of
     * taps pays for it once, short enough that a device taking playback in between is noticed.
     */
    private const val DEVICES_FRESH_MS = 10_000L
    /** A transport command waits that long for the page to load before it is dropped. */
    private const val READY_WAIT_MS = 30_000L

    /** Shuffle-play a list: Spotify picks the first track of its own shuffled context. */
    fun shufflePlay(songs: List<SongsModel>) {
        if (songs.isEmpty()) return
        LocalPlayer.stop("shuffle play")
        val ctx = contextRegistry[songs.first().url]
        intendPlaying()
        transport {
            api.player.setShuffle(true)
            if (ctx == null) {
                // No registered context: play the list in a shuffled order (first
                // track now, the rest queued), not one random song alone. Capped at
                // SHUFFLE_QUEUE_MAX tracks: the queue is the user's Spotify queue,
                // which outlives this list and follows them to every device, so
                // queuing all of Liked Songs would bury whatever they play next.
                val order = songs.shuffled().take(SHUFFLE_QUEUE_MAX)
                api.player.play(order.first().url)
                if (order.size > 1) api.player.addToQueue(order.drop(1).map { it.url })
            } else api.player.play(ctx)
            // A play command may reset the options: make sure shuffle sticks.
            kotlinx.coroutines.delay(1500)
            api.player.setShuffle(true)
        }
    }

    fun setShuffle(on: Boolean) { Haptics.toggle(on); if (LocalPlayer.active.value) { LocalPlayer.setShuffle(on); return }; command { api.player.setShuffle(on) } }

    /** 0 = off, 1 = context, 2 = track. */
    private val _repeatMode = mutableStateOf(0)
    val repeatMode: State<Int> get() = _repeatMode

    fun setRepeat(on: Boolean) = setRepeatMode(if (on) 1 else 0)

    fun setRepeatMode(mode: Int) {
        if (LocalPlayer.active.value) { _repeatMode.value = mode; LocalPlayer.setRepeatMode(mode); return }
        Haptics.toggle(mode != 0)
        _repeatMode.value = mode
        boundState?.repeat?.value = mode != 0
        command { api.player.setRepeat(Repeat.entries[mode.coerceIn(0, 2)]) }
    }

    fun cycleRepeat() = setRepeatMode((_repeatMode.value + 1) % 3)

    /** Podcast playback speed (Spotify refuses it on music). */
    fun setSpeed(speed: Double) {
        _speed.value = speed
        command { api.player.setSpeed(speed) }
    }

    private val _speed = mutableStateOf(1.0)
    /** The speed Spotify reports for what plays (podcasts only); 1.0 for music. */
    val speed: State<Double> get() = _speed

    /** Lands within the episode when skipping: Spotify refuses a position past the end. */
    fun skipBy(deltaMs: Long) {
        val duration = getDuration()
        val target = (getCurrentPosition() + deltaMs).coerceAtLeast(0L)
        seekTo(if (duration > 0) target.coerceAtMost(duration - 1_000L) else target)
    }

    /** "Add to queue" for a podcast episode (its uri, not a track id). */
    fun addEpisodeToQueue(url: String) {
        val id = url.removePrefix("episode:").takeIf { url.startsWith("episode:") } ?: return
        Haptics.confirm()
        command { api.player.addToQueue(listOf("spotify:episode:$id")) }
    }

    /**
     * What plays is a podcast episode: the player shows its own controls (30-second-free
     * skips, speed, no shuffle), not the music ones.
     */
    val isEpisode: Boolean get() = _nowPlaying.value.uri.startsWith("spotify:episode:")

    fun lyricsTrack(s: SongsModel) = com.music.spotui.data.api.LyricsApi.Track(
        trackId = s.spotifyTrackId, title = s.title, artist = s.singer, album = s.album,
        durationMs = s.durationMs.toLong().takeIf { it > 0 } ?: durationMs, coverUrl = s.coverUri,
    )

    /** The lyrics request for what is playing now. */
    fun currentLyricsTrack(): com.music.spotui.data.api.LyricsApi.Track? {
        val st = boundState ?: return null
        val title = st.title.value
        if (title.isBlank()) return null
        // Reported: Ladbroke Grove showing another song's lyrics. The id is the one of the song on
        // screen (the phone's player's own song, else Spotify's state), not [currentTrackId],
        // which a rescue or an ad cover can leave on another song for a moment.
        val id = (if (LocalPlayer.active.value) LocalPlayer.current()?.let(::spotifyIdOf) else null)
            ?: trackIdOf(_nowPlaying.value.uri).ifBlank { null }
            ?: currentTrackId
        return com.music.spotui.data.api.LyricsApi.Track(
            trackId = id, title = title, artist = st.singer.value, album = st.album.value,
            durationMs = durationMs, coverUrl = st.coverUri.value,
        )
    }

    /** Save / remove the current track in Liked Songs. */
    fun setLiked(on: Boolean) {
        if (LocalPlayer.active.value) return // a local file is not in the Spotify library
        Haptics.toggle(on)
        val uri = pendingItemUri ?: _nowPlaying.value.uri.ifBlank { if (currentTrackId.isNotBlank()) SPOTIFY_TRACK_PREFIX + currentTrackId else "" }
        if (uri.isBlank()) { boundState?.likeState?.value = on; return }
        setSaved(uri, on)
    }

    // ── Library state (Liked Songs, saved albums / playlists, followed artists) ──
    /** What Spotify's library says about each uri seen so far; every screen reads this. */
    val library: androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean> =
        androidx.compose.runtime.mutableStateMapOf()

    /** Confirmed by Spotify less than that long ago: not asked for again (see [libraryContains]). */
    private const val SAVED_FRESH_MS = 60_000L

    /** When Spotify (or the user's own tap) last settled each uri. */
    private val savedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** One request in flight per uri list, so two callers asking share it. */
    private val savedFlights =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<Boolean>?>>()
    private val savedFlightLock = kotlinx.coroutines.sync.Mutex()

    // The user's last like/unlike wins briefly over states that were already in flight.
    @Volatile private var intentUri = ""
    @Volatile private var intentValue = false
    @Volatile private var intentUntil = 0L

    private fun likedFor(uri: String, reported: Boolean): Boolean =
        if (uri == intentUri && SystemClock.elapsedRealtime() < intentUntil) intentValue else reported

    private fun onLibraryItem(uri: String, saved: Boolean) {
        if (uri == intentUri && SystemClock.elapsedRealtime() < intentUntil && saved != intentValue) return
        library[uri] = saved
        savedAt[uri] = SystemClock.elapsedRealtime()
        if (uri == (pendingItemUri ?: _nowPlaying.value.uri)) {
            boundState?.likeState?.value = saved
            pushNotification(null, saved)
        }
        if (!saved && uri.startsWith(SPOTIFY_TRACK_PREFIX)) {
            val id = trackIdOf(uri)
            com.music.spotui.data.api.Api.LikedCache.tracks =
                com.music.spotui.data.api.Api.LikedCache.tracks?.filterNot { it.spotifyTrackId == id }
        }
    }

    // Rows ask for their saved state one by one; ask Spotify in one batch per frame.
    private val wantedSaved = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private val flushSaved = Runnable {
        val uris = synchronized(wantedSaved) { wantedSaved.toList().also { wantedSaved.clear() } }
        if (uris.isNotEmpty()) scope.launch { uris.chunked(50).forEach { libraryContains(it) } }
    }

    /** Make sure [uri]'s saved state ends up in [library]. */
    fun requestSaved(uri: String) {
        if (uri.isBlank() || library.containsKey(uri)) return
        if (wantedSaved.add(uri)) { main.removeCallbacks(flushSaved); main.postDelayed(flushSaved, 32) }
    }

    /** Swipe to the next track: show it right away, then skip. */
    fun swipeNext() {
        if (LocalPlayer.active.value) { next(); return }
        _nowPlaying.value.next?.let { n ->
            markPending(n.spotifyTrackId)
            boundState?.updateSongState(n.coverUri, n.title, n.singer, true, n.id, 0, n.album)
            durationMs = n.durationMs.toLong()
            pushNotification(n, false)
        }
        next()
    }

    // A seek sent and not yet confirmed by the page: the bar holds the spot asked for meanwhile.
    @Volatile private var seekHeldUntil = 0L
    @Volatile private var seekHeldUri = ""
    private const val SEEK_HOLD_MS = 2_500L
    private const val SEEK_MATCH_MS = 1_500L

    fun seekTo(ms: Long) {
        if (LocalPlayer.active.value) { LocalPlayer.seekTo(ms); return }
        positionMs = ms
        positionAt = SystemClock.elapsedRealtime()
        seekHeldUri = _nowPlaying.value.uri
        seekHeldUntil = SystemClock.elapsedRealtime() + SEEK_HOLD_MS
        command { api.player.seek(ms) }
    }

    /** Which of [uris] are saved in the user's library (Liked Songs / saved albums…). */
    suspend fun libraryContains(uris: List<String>): Set<String> {
        if (uris.isEmpty()) return emptySet()
        val now = SystemClock.elapsedRealtime()
        // A page prefetch and the page opening ask for the same list within a second, and the
        // rows of a list ask again for what the list just confirmed: only what is unknown (or
        // old enough to have changed elsewhere) goes to Spotify.
        val (known, unknown) = uris.partition { library.containsKey(it) && now - (savedAt[it] ?: 0L) < SAVED_FRESH_MS }
        val out = known.filterTo(mutableSetOf()) { library[it] == true }
        if (unknown.isEmpty()) return out
        val flags = savedFlags(unknown) ?: return out
        val saved = unknown.filterIndexed { i, _ -> flags.getOrNull(i) == true }.toSet()
        main.post {
            for (u in unknown) {
                if (u == intentUri && SystemClock.elapsedRealtime() < intentUntil) continue
                library[u] = u in saved
                savedAt[u] = now
            }
        }
        return out + saved
    }

    /** [uris] in one request; two callers asking the same list share that one request. */
    private suspend fun savedFlags(uris: List<String>): List<Boolean>? {
        val key = uris.sorted().joinToString("\n")
        val flight = savedFlightLock.withLock {
            savedFlights[key] ?: scope.async {
                try {
                    api.library.contains(uris)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }.also { d ->
                savedFlights[key] = d
                d.invokeOnCompletion { savedFlights.remove(key, d) }
            }
        }
        return try {
            flight.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Bumped at every like / unlike of a track: the Liked Songs page refreshes its top. */
    val likedChanges = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Like / unlike a track by id. */
    fun setTrackSaved(trackId: String, on: Boolean) {
        if (trackId.isBlank()) return
        Haptics.toggle(on)
        setSaved(SPOTIFY_TRACK_PREFIX + trackId, on)
    }

    /** Save / remove any item (album, playlist, track, artist, show, episode) in the user's library. */
    fun setSaved(uri: String, on: Boolean) {
        intentUri = uri
        intentValue = on
        intentUntil = SystemClock.elapsedRealtime() + 3000
        onLibraryItem(uri, on)
        val track = uri.startsWith(SPOTIFY_TRACK_PREFIX)
        val write = libraryWrites.incrementAndGet()
        scope.launch {
            // One write at a time; a refused one is undone on screen if no newer tap replaced it.
            libraryLock.withLock {
                runCatching {
                    if (uri.startsWith("spotify:playlist:")) {
                        if (on) api.playlists.follow(uri) else api.playlists.unfollow(uri)
                    } else {
                        if (on) api.library.add(listOf(uri)) else api.library.remove(listOf(uri))
                    }
                }.onSuccess {
                    if (track) likedChanges.value++
                    else com.music.spotui.data.api.SpotifySync.libraryChanges.tryEmit(Unit)
                }.onFailure {
                    Log.w(TAG, "library change failed: ${it.message}")
                    if (write == libraryWrites.get()) {
                        intentUntil = 0
                        onLibraryItem(uri, !on)
                        android.widget.Toast.makeText(Graph.app, app.myspoti.engine.R.string.library_change_failed, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
    private val libraryLock = kotlinx.coroutines.sync.Mutex()
    private val libraryWrites = java.util.concurrent.atomic.AtomicInteger()

    // ── Music video: Spotify's own clips are not played by this engine; the YouTube
    // clips (MusicVideoController) are. These keep the player screen's contract. ──
    data class VideoState(val available: Boolean = false, val on: Boolean = false, val ready: Boolean = false, val aspect: Float = 0f, val placed: Boolean = false)
    private val _video = mutableStateOf(VideoState())
    val video: State<VideoState> get() = _video

    data class VideoSlot(val left: Float, val top: Float, val width: Float, val height: Float, val visible: android.graphics.RectF)
    val videoSlot = mutableStateOf<VideoSlot?>(null)
    @Volatile var videoSlotOwner: Any? = null
    val videoFullscreen = mutableStateOf(false)

    fun setVideo(on: Boolean) {
        _video.value = _video.value.copy(on = false, ready = false)
        videoFullscreen.value = false
    }

    val engineBounds = mutableStateOf<IntArray?>(null)

    fun setVideoLayout(mode: String?, x: Float = 0f, y: Float = 0f, w: Float = 0f, h: Float = 0f, viewW: Float = 0f) {}

    // ── Spotify Connect ──
    data class ConnectDevice(val id: String, val name: String, val type: String, val isSelf: Boolean, val isActive: Boolean)

    private val _activeDevice = mutableStateOf<ConnectDevice?>(null)
    /** The device currently playing, when known and not this one. */
    val activeDevice: State<ConnectDevice?> get() = _activeDevice

    private fun refreshDevice() {
        scope.launch {
            runCatching { api.devices.refresh() }
            val active = api.devices.devices.value.firstOrNull { it.active }
            _activeDevice.value = active?.takeIf { !it.local }?.let { ConnectDevice(it.id, it.name, it.type, false, true) }
            active?.volume?.let { if (SystemClock.elapsedRealtime() > volumeHoldUntil) remoteVolume = (it * 100).toInt().coerceIn(0, 100) }
            PlaybackService.setPlaybackDevice(_activeDevice.value != null, remoteVolume)
        }
    }

    /** Devices of the account, this phone first. */
    suspend fun devices(): List<ConnectDevice> {
        runCatching { api.devices.refresh() }
        val list = api.devices.devices.value.map { ConnectDevice(it.id, it.name, it.type, it.local, it.active) }
            .sortedWith(compareByDescending<ConnectDevice> { it.isSelf }.thenBy { it.name })
        _activeDevice.value = list.firstOrNull { it.isActive && !it.isSelf }
        return list
    }

    /** The other device picked in Myspoti to play on; null: this phone. */
    @Volatile private var chosenRemote: String? = null

    /**
     * Another device took playback without being picked here (the Spotify app opened on the
     * same account, for instance): Myspoti's play, skip and previous then drove that device,
     * where a free account's commands are refused. The music comes back to this phone first.
     */
    /** When [takeBackPlayback] last read the device list; 0 = never read (read it now). */
    @Volatile private var devicesFreshUntil = 0L

    private suspend fun takeBackPlayback() {
        // The device list as Spotify has it now: the one kept here is only refreshed on a song
        // change, and after a cold start it does not know a device that took playback before.
        // But this used to run on EVERY tap, i.e. a server round trip before the song was even
        // asked for: measured 963 ms from tap to sound against 554 ms for a skip, which takes the
        // same playback path without this call. The list is read again only once the entry is
        // older than [DEVICES_FRESH_MS] — a takeover within those seconds is still caught by the
        // play check (the page does not move, the play is sent again) and by the next read.
        // Measured (15/10 run): this refresh answers from the page's cache in 8-36 ms, so it is not
        // what makes a tap slower than a skip (963 vs 554 ms then) — keeping it unconditional keeps
        // "a device that took playback is pulled back at once" (beta.7 behaviour). The timing stays
        // in the log because the day it becomes slow, that line says so.
        devicesFreshUntil = 0L
        val started = System.currentTimeMillis()
        kotlinx.coroutines.withTimeoutOrNull(DEVICES_WAIT_MS) { runCatching { api.devices.refresh() } }
        Log.i(TAG, "device list read in ${System.currentTimeMillis() - started} ms")
        val active = api.devices.devices.value.firstOrNull { it.active }
        _activeDevice.value = active?.takeIf { !it.local }?.let { ConnectDevice(it.id, it.name, it.type, false, true) }
        val remote = _activeDevice.value ?: return
        if (remote.id == chosenRemote) return
        Log.i(TAG, "playback taken by ${remote.name}: pulled back here")
        // A pull-back can land on this phone at 0:00 (reported: "sometimes on Connect the sound
        // starts over"). The position is remembered across the pull and restored only when the same
        // item really rolled back — a new play right after this call asks for its own position.
        val before = api.player.state.value?.let { s -> s.item?.uri?.let { uri -> uri to s.positionAt(System.currentTimeMillis()) } }
        // Bounded: a transfer from a device that went away can leave the page's promise
        // pending for ever, and every later command waiting behind it.
        val pulled = kotlinx.coroutines.withTimeoutOrNull(PULL_BACK_WAIT_MS) { runCatching { api.devices.pullHere() } }
        // Whatever happened, the list just changed under us: read it again next time.
        devicesFreshUntil = 0L
        if (pulled?.isSuccess != true) Log.w(TAG, "pull here failed: ${pulled?.exceptionOrNull()?.message ?: "no answer"}")
        // No answer: the page's Connect layer waits on that device and would hold every later
        // command. A new page claims playback for itself at the first command.
        if (pulled == null) {
            Log.w(TAG, "pull here hangs: player page reloaded")
            MyspotiRuntime.spotify.player.reloadPage()
        }
        _activeDevice.value = null
        PlaybackService.setPlaybackDevice(false, remoteVolume)
        kotlinx.coroutines.delay(PULL_BACK_SETTLE_MS)
        // Same item but an earlier position: the page restarted it. Put the listener back where they
        // were. Anything else (a different item, a position that did not move back) is left alone.
        before?.let { (uri, pos) ->
            val now = api.player.state.value
            val at = now?.positionAt(System.currentTimeMillis()) ?: return@let
            if (now.item?.uri == uri && pos > 3_000 && at < pos - 3_000) {
                Log.i(TAG, "playback came back at $at ms on the same item: back to $pos ms")
                runCatching { api.player.seek(pos) }
            } else {
                Log.i(TAG, "playback came back at $at ms (item ${now.item?.uri})")
            }
        }
    }

    /** Move playback to [device] (Spotify Connect transfer). */
    fun transferTo(device: ConnectDevice) {
        Haptics.confirm()
        chosenRemote = if (device.isSelf) null else device.id
        _activeDevice.value = if (device.isSelf) null else device
        command { if (device.isSelf) api.devices.pullHere() else api.devices.transfer(device.id) }
    }

    /** Volume (0..100) of the device that plays, as last reported. */
    @Volatile var remoteVolume = 100
        private set
    @Volatile private var volumeHoldUntil = 0L

    /** Set the volume of the device that plays (volume keys, system slider). */
    fun setRemoteVolume(volume: Int) {
        remoteVolume = volume.coerceIn(0, 100)
        volumeHoldUntil = SystemClock.elapsedRealtime() + 1500
        command { api.player.setVolume(remoteVolume / 100.0) }
        PlaybackService.setPlaybackDevice(_activeDevice.value != null, remoteVolume)
    }

    // ── Sleep timer ──
    private val _sleepEndsAt = mutableStateOf<Long?>(null)   // elapsedRealtime, or -1 = end of track
    val sleepEndsAt: State<Long?> get() = _sleepEndsAt
    private val sleepRunnable = Runnable { _sleepEndsAt.value = null; pauseSilently() }
    private var sleepTrackId: String? = null

    /** [minutes] null = off, 0 = at the end of the current track. */
    fun setSleepTimer(minutes: Int?) {
        main.removeCallbacks(sleepRunnable)
        main.removeCallbacks(endOfTrackWatch)
        sleepTrackId = null
        when {
            minutes == null -> _sleepEndsAt.value = null
            minutes == 0 -> {
                // Any source (song, episode, local file, repeat one): the uri and the clock.
                sleepTrackId = _nowPlaying.value.uri.ifBlank { currentTrackId }
                _sleepEndsAt.value = -1L
                main.removeCallbacks(endOfTrackWatch); main.post(endOfTrackWatch)
            }
            else -> {
                _sleepEndsAt.value = SystemClock.elapsedRealtime() + minutes * 60_000L
                main.postDelayed(sleepRunnable, minutes * 60_000L)
            }
        }
    }

    private fun checkEndOfTrackTimer(@Suppress("UNUSED_PARAMETER") newTrackId: String) {
        // Done by [endOfTrackWatch], which pauses before the next item starts.
    }

    /** "End of track": pauses just before the item ends, or as soon as another one plays. */
    private val endOfTrackWatch = object : Runnable {
        override fun run() {
            val t = sleepTrackId ?: return
            val uri = _nowPlaying.value.uri.ifBlank { currentTrackId }
            val duration = getDuration()
            val moved = uri.isNotBlank() && uri != t
            val atEnd = duration > 0 && isPlaying() && getCurrentPosition() >= duration - END_OF_TRACK_MARGIN_MS
            if (moved || atEnd) {
                sleepTrackId = null
                _sleepEndsAt.value = null
                pauseSilently()
                return
            }
            main.postDelayed(this, 250)
        }
    }

    // ── Queue (the API pushes every change, nothing to poll) ──
    fun watchQueue(on: Boolean) {}
    fun requestQueue() {}

    private fun apiItem(item: QueueItem): app.myspoti.api.NowPlaying? =
        apiQueue?.let { q -> (q.queued + q.nextUp).firstOrNull { it.uri == item.uri && (item.uid.isBlank() || it.uid == item.uid) } }

    /** "Play next": first in the queue, right after the current track. */
    fun playNext(trackId: String) {
        if (trackId.isBlank()) return
        Haptics.confirm()
        command { api.player.playNext(listOf(SPOTIFY_TRACK_PREFIX + trackId)) }
    }

    fun addToQueue(trackId: String) {
        if (trackId.isBlank()) return
        Haptics.confirm()
        command { api.player.addToQueue(listOf(SPOTIFY_TRACK_PREFIX + trackId)) }
    }

    fun skipTo(item: QueueItem) {
        if (item.provider == LOCAL) { item.uid.toIntOrNull()?.let(LocalPlayer::skipTo); return }
        val id = trackIdOf(item.uri)
        if (id.isNotBlank()) markPending(id)
        boundState?.updateSongState(item.song.coverUri, item.song.title, item.song.singer, true, item.song.id, 0, item.song.album)
        durationMs = item.song.durationMs.toLong()
        pushNotification(item.song, false)
        val target = apiItem(item) ?: return
        transport(waitReady = !stateSeen) { api.player.skipTo(target) }
    }

    /** "Clear queue": drops the tracks the user queued (not the context's next ones). */
    fun clearQueue() {
        _queue.value = _queue.value.copy(queued = emptyList())
        command { api.player.clearQueue() }
    }

    /** Move [item] just before / after [target] (same section of the queue). */
    fun reorder(item: QueueItem, target: QueueItem, after: Boolean) {
        if (item.provider == LOCAL) {
            val from = item.uid.toIntOrNull() ?: return
            val t = target.uid.toIntOrNull() ?: return
            LocalPlayer.move(from, if (after) (if (from < t) t else t + 1) else (if (from < t) t - 1 else t))
            return
        }
        val a = apiItem(item) ?: return
        val b = apiItem(target) ?: return
        command { api.player.moveInQueue(a, b, after) }
    }

    /** Move a "next up" track into the queue, right after the current one. */
    fun moveToQueueFront(item: QueueItem) {
        if (item.provider == LOCAL) { item.uid.toIntOrNull()?.let(LocalPlayer::moveNext); return }
        val a = apiItem(item) ?: return
        command {
            api.player.addToQueue(listOf(a.uri))
            api.player.removeFromQueue(listOf(a))
        }
    }

    fun removeFromQueue(item: QueueItem) {
        if (item.provider == LOCAL) { item.uid.toIntOrNull()?.let(LocalPlayer::remove); return }
        _queue.value = _queue.value.let { q -> q.copy(queued = q.queued - item, nextUp = q.nextUp - item) }
        val a = apiItem(item) ?: return
        command { api.player.removeFromQueue(listOf(a)) }
    }

    fun isPlaying(): Boolean = if (LocalPlayer.active.value) LocalPlayer.isPlaying() else playing
    fun getDuration(): Long = if (LocalPlayer.active.value) LocalPlayer.duration() else durationMs

    fun getCurrentPosition(): Long {
        if (LocalPlayer.active.value) return LocalPlayer.position()
        return enginePosition()
    }

    /** Spotify's position now (whatever the phone's player does). */
    fun enginePosition(): Long {
        val base = positionMs
        if (!playing || isBuffering) return base
        val now = base + (SystemClock.elapsedRealtime() - positionAt)
        return if (durationMs > 0) now.coerceAtMost(durationMs) else now
    }

    /** A local file starts: Spotify pauses (wherever it plays). */
    fun pauseEngineForLocal() {
        localStartedAt = SystemClock.elapsedRealtime()
        engineUriBeforeLocal = _nowPlaying.value.uri
        engineRepaused = false
        if (playing) command { api.player.pause() }
        playing = false
        // The local player keeps the output open itself; the engine's states, which
        // would close the silent stream, are ignored while it plays.
        SpeakerKeepAlive.set(false)
    }

    private var localStartedAt = 0L
    /** What the engine played when the local file started (to tell a pause that did not take from a takeover). */
    private var engineUriBeforeLocal = ""
    private var engineRepaused = false

    /**
     * The engine reports playing while a local file plays. Two streams must never play
     * at once: a pause that did not take (the engine was not ready) is sent once more;
     * anything else is Spotify taking over (a Connect "play on this phone", a resume from
     * another device), and the local player yields. True when the state is to be ignored.
     */
    private fun engineWhileLocal(s: PlayerState): Boolean {
        if (s.isPaused) return true
        // A hand-over loading: Spotify is meant to play until the switch.
        if (LocalPlayer.inHandover) return true
        // Reported: silence after a weak-signal rescue — the page, reloaded to get its device back,
        // played the same song, and the phone's player gave way to it while Spotify could not
        // play. The song the phone covers playing on Spotify too: Spotify is paused, every time.
        val engineId = trackIdOf(s.item?.uri.orEmpty())
        if (LocalPlayer.rescuing && engineId.isNotBlank() && engineId == currentTrackId) {
            if (SystemClock.elapsedRealtime() - lastRepauseAt > 1_500) {
                lastRepauseAt = SystemClock.elapsedRealtime()
                app.myspoti.host.android.Logbook.log("Spotify started ${s.item?.name} too while the phone plays it: Spotify paused")
                command { api.player.pause() }
            }
            return true
        }
        // The page's last states from before the pause reached it.
        if (SystemClock.elapsedRealtime() - localStartedAt < LOCAL_GRACE_MS) return true
        if (s.item?.uri == engineUriBeforeLocal && !engineRepaused) {
            engineRepaused = true
            Log.i(TAG, "engine still playing under a local file: pausing it again")
            command { api.player.pause() }
            return true
        }
        Log.i(TAG, "engine started playing: the local player yields")
        LocalPlayer.stop("Spotify started ${s.item?.name}")
        return false
    }

    /** The local player's track / state, shown like any other (player, mini player, notification). */
    fun onLocalState(t: com.music.spotui.data.local.LocalTrack, isPlaying: Boolean, pos: Long, dur: Long) {
        main.post {
            // A hand-over loading: what shows (and Spotify's position) stays Spotify's until the switch.
            if (LocalPlayer.inHandover) return@post
            if (!LocalPlayer.fallbackMode && !LocalPlayer.rescuing) currentTrackId = ""
            playing = isPlaying; positionMs = pos; positionAt = SystemClock.elapsedRealtime(); durationMs = dur
            bufferingState.value = false
            val uri = "local:${t.id}"
            if (_nowPlaying.value.uri != uri) _nowPlaying.value = NowPlaying(uri = uri, contextName = LocalPlayer.contextName)
            val song = localSong(t, dur)
            boundState?.let { st ->
                st.likeState.value = false
                st.updateSongState(song.coverUri, song.title, song.singer, isPlaying, song.id, 0, song.album)
            }
            pushNotification(song, false)
            val source = if (t.uri.scheme == "file") com.music.spotui.data.local.ListenHistory.Source.DOWNLOAD
                else com.music.spotui.data.local.ListenHistory.Source.LOCAL
            trackListen(uri, song, source, isPlaying)
        }
    }

    private fun localSong(t: com.music.spotui.data.local.LocalTrack, dur: Long = t.durationMs) =
        SongsModel(id = ("local:" + t.id).hashCode() and 0x7fffffff, title = t.title, album = t.album,
            singer = t.artist, coverUri = t.artUri.toString(), url = "local:${t.uri}", durationMs = dur.toInt())

    /** The local player's queue: [upcoming] are the songs after [current], with their list index as uid. */
    fun onLocalQueue(current: com.music.spotui.data.local.LocalTrack, upcoming: List<Pair<Int, com.music.spotui.data.local.LocalTrack>>) {
        main.post {
            if (!LocalPlayer.active.value) return@post
            _queue.value = EngineQueue(
                current = localSong(current),
                nextUp = upcoming.map { (i, t) -> QueueItem(localSong(t), "local:${t.id}", i.toString(), LOCAL) },
            )
        }
    }

    /** True while a crossfade is fading this song out, or the next one in (see [SpotifyPlayer]). */
    fun isCrossfadeActive(): Boolean =
        MyspotiRuntime.isStarted && MyspotiRuntime.spotify.player.isCrossfading()
    fun release() {}

    // ── Play-key helpers (url = "spotify:track:<id>|<search text>") ──

    private val featSearchPattern = Regex("""\s*[\(\[]\s*(feat|ft)\..*?[\)\]]""", RegexOption.IGNORE_CASE)

    fun buildSpotifyPlayQuery(spotifyTrackId: String, title: String, artist: String): String {
        val searchText = listOf(title.replace(featSearchPattern, "").trim(), artist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        return if (spotifyTrackId.isBlank()) searchText else "$SPOTIFY_TRACK_PREFIX$spotifyTrackId|$searchText"
    }

    private fun spotifyTrackIdForPlayback(song: String): String? =
        if (song.startsWith(SPOTIFY_TRACK_PREFIX)) {
            song.removePrefix(SPOTIFY_TRACK_PREFIX).substringBefore('|').takeIf { it.isNotBlank() }
        } else {
            null
        }

    // Media cache for the looping Canvas video on the now-playing screen.
    @Volatile private var mediaCache: androidx.media3.datasource.cache.SimpleCache? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    internal fun mediaCache(context: Context): androidx.media3.datasource.cache.SimpleCache =
        mediaCache ?: synchronized(this) {
            mediaCache ?: androidx.media3.datasource.cache.SimpleCache(
                java.io.File(context.cacheDir, "media"),
                androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(64L * 1024 * 1024),
                androidx.media3.database.StandaloneDatabaseProvider(context),
            ).also { mediaCache = it }
        }
}
