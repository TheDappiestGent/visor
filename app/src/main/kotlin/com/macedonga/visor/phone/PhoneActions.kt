package com.macedonga.visor.phone

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.service.media.MediaBrowserService
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import com.macedonga.visor.R
import com.macedonga.visor.core.assistant.MediaControl
import com.macedonga.visor.core.assistant.NowPlaying
import com.macedonga.visor.core.assistant.Phone
import com.macedonga.visor.core.assistant.PhoneDone
import com.macedonga.visor.notify.MirrorListener
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone's side of directions and music by voice. The map app gets a directions link; the music app is asked through
 * its media session or media browser service, the way the Meta app plays partner music. An app in the background may
 * open another only as a companion app ([companionAssociated]); otherwise, and while the phone is locked, it waits in a
 * notification.
 */
@Singleton
class PhoneActions @Inject constructor(@ApplicationContext private val context: Context, private val spotify: SpotifySearch, private val tidal: Tidal) : Phone {
    private val pm = context.packageManager
    private val listener = ComponentName(context, MirrorListener::class.java)
    private val prefs = context.getSharedPreferences("phone_actions", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    /** TIDAL's app turned a shuffle down since Visor started. */
    @Volatile private var tidalKeepsShuffle = false

    private val _notes = MutableSharedFlow<String>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notes: SharedFlow<String> = _notes.asSharedFlow()

    override suspend fun directions(destination: String, mode: String): PhoneDone {
        val link = Uri.parse(DIRECTIONS).buildUpon().appendQueryParameter("api", "1").appendQueryParameter("destination", destination)
            .apply { if (mode in MODES) appendQueryParameter("travelmode", mode) }.build()
        val route = Intent(Intent.ACTION_VIEW, link)
        // A map app that opens the link shows the route; without one, the place in whichever map app the phone has.
        val maps = pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=x")), PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }.toSet()
        val intent = if (maps.isEmpty() || handler(route) in maps) route else Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(destination)))
        val app = handler(intent)?.let(::label).orEmpty()
        note("Directions to \"$destination\"${if (mode.isNotEmpty()) " by $mode" else ""} in ${app.ifEmpty { "the app the phone picks" }}")
        return open(intent, DIRECTIONS_ID, context.getString(R.string.phone_directions, destination), app)
    }

    override suspend fun play(query: String, app: String, shuffle: Boolean): PhoneDone {
        if (shuffle) mixed(query, app)?.let { return it }
        val done = start(query, app)
        if (!shuffle || done.failure != null || done.opened || done.tapToOpen) return done
        val c = sessions()?.let { s -> s.firstOrNull { it.playing() && label(it.packageName) == done.app } } ?: return done.copy(gaveUp = "not shuffled")
        shuffle(c, true)?.let { why ->
            // The app has none to give: then a shuffled copy, from now on at once.
            if (c.packageName == Tidal.PACKAGE && !tidalKeepsShuffle) {
                tidalKeepsShuffle = true
                mixed(query, app)?.let { return it }
            }
            return done.copy(gaveUp = "not shuffled, $why")
        }
        // Shuffle keeps the track that plays: the next one is the first by chance.
        val first = c.item()
        c.transportControls.skipToNext()
        withTimeoutOrNull(RESUME_WAIT_MS) { while (c.item() == first) delay(POLL_MS) }
        return played(c.packageName, done.app, c)
    }

    /** TIDAL's [query] from a shuffled copy, once its app has turned shuffle down; null to try the other way. */
    private suspend fun mixed(query: String, app: String): PhoneDone? {
        if (!tidalKeepsShuffle || !tidal.ready || query.isEmpty()) return null
        val sessions = sessions()
        if ((if (app.isNotEmpty()) named(app, sessions) else chosen(sessions)) != Tidal.PACKAGE) return null
        val item = tidal.find(query) ?: return null
        val copy = runCatching { tidal.shuffled(item) }.getOrElse {
            if (it is CancellationException) throw it
            note("No shuffled copy of \"${item.name}\": ${it.message}")
            val done = playTidal(item)
            return done.copy(gaveUp = listOf("not shuffled, ${it.message}", done.gaveUp).filter(String::isNotEmpty).joinToString("; "))
        }
        val done = playTidal(copy)
        return if (done.playing.isEmpty()) done else done.copy(playing = "${item.name}, shuffled, starting with ${done.playing}")
    }

    private suspend fun start(query: String, app: String): PhoneDone {
        val sessions = sessions()
        val pkg = (if (app.isNotEmpty()) named(app, sessions) else chosen(sessions))
            ?: return PhoneDone("", if (app.isNotEmpty()) "there is no app called $app on the phone" else "no app was named and none played lately; ask which one")
        val label = label(pkg)
        note("Playing \"$query\" in $label")
        // Spotify takes no search from another app, but opens a track by its uri.
        if (pkg == SPOTIFY && query.isNotEmpty() && spotify.ready) spotify.trackFor(query, ::note)?.let { track ->
            val done = open(Intent(Intent.ACTION_VIEW, Uri.parse(track.uri)).setPackage(pkg), PLAY_ID, context.getString(R.string.phone_play, query), label)
            if (!done.opened) return done
            prefs.edit().putString(LAST, pkg).apply()
            note("Playing ${track.name} in $label")
            return PhoneDone(label, playing = track.name)
        }
        // TIDAL finds it itself. Behind a locked screen its link may wait for a tap: the ways below need none.
        var waits: PhoneDone? = null
        if (pkg == Tidal.PACKAGE && query.isNotEmpty() && tidal.ready) tidal.find(query)?.let { item ->
            val done = playTidal(item)
            if (done.failure == null && !done.tapToOpen) return done
            waits = done.takeIf { it.tapToOpen }
        }
        // The step that did not play it, for the answer.
        var gaveUp = ""
        // Its session when it has one; then its media browser service, which an app may refuse to an app it does not know.
        sessions?.firstOrNull { it.packageName == pkg }?.takeIf { it.takes(PlaybackState.ACTION_PLAY_FROM_SEARCH) }?.let { c ->
            if (playIn(c, query)) return played(pkg, label, c)
            gaveUp = "$label's session took the search and played nothing"
            note("$label's session did not play it")
        }
        val browsed = browse(pkg)
        if (browsed == null && browserService(pkg) != null) gaveUp = "$label's media browser did not let Visor in"
        browsed?.let { (browser, c) ->
            try {
                // A session may accept a search and play nothing; its browser's search, played by id, still works.
                if (query.isNotEmpty()) gaveUp = playFound(label, browser, c, query) ?: return played(pkg, label, c)
                if (playIn(c, query)) return played(pkg, label, c)
                if (gaveUp.isEmpty()) gaveUp = "$label's media browser took the search and played nothing"
                note("$label's media browser did not play it")
            } finally {
                main.post { browser.disconnect() }
            }
        }
        waits?.let { return it }
        // Then the app itself, opened on the search.
        val search = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, if (query.isEmpty()) "vnd.android.cursor.item/*" else "vnd.android.cursor.item/audio")
        if (query.isNotEmpty()) search.putExtra(MediaStore.EXTRA_MEDIA_TITLE, query)
        if (pm.resolveActivity(search, 0) == null) return PhoneDone(label, "$label does not take searches from other apps", gaveUp = gaveUp)
        prefs.edit().putString(LAST, pkg).apply()
        return open(search, PLAY_ID, context.getString(R.string.phone_play, query.ifEmpty { label }), label).copy(gaveUp = gaveUp)
    }

    /** Opens [item] in the TIDAL app by its link and waits for it to play there; a link that only opened it says so. */
    suspend fun playTidal(item: TidalItem): PhoneDone {
        val label = label(Tidal.PACKAGE)
        val link = item.links.map { Intent(Intent.ACTION_VIEW, Uri.parse(it)).setPackage(Tidal.PACKAGE) }
            .firstOrNull { pm.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY) != null }
            ?: return PhoneDone(label, "the TIDAL app is not on the phone, or does not open its links")
        fun session() = sessions()?.firstOrNull { it.packageName == Tidal.PACKAGE }
        val before = session()?.takeIf { it.playing() }?.item()
        val done = open(link, PLAY_ID, context.getString(R.string.phone_play, item.name), label)
        if (done.failure != null) return done
        prefs.edit().putString(LAST, Tidal.PACKAGE).apply()
        val how = if (link.dataString == item.links.last()) "its page" else "its autoplay link"
        val playing = withTimeoutOrNull(OPEN_WAIT_MS) {
            var c: MediaController? = null
            while (c == null) {
                delay(POLL_MS)
                c = session()?.takeIf { it.playing() && (before == null || it.item() != before) }
            }
            c
        }
        if (playing != null) return played(Tidal.PACKAGE, label, playing)
        note("$label got $how for \"${item.name}\" and did not start it${if (done.tapToOpen) ", the phone being locked or Visor in the background" else ""}")
        return done.copy(gaveUp = "$label did not start it by itself")
    }

    override suspend fun control(control: MediaControl): PhoneDone {
        val sessions = sessions()
        val c = sessions?.let { s -> s.firstOrNull { it.playing() } ?: s.firstOrNull() }
        if (c == null) {
            // Without a session to see, the phone still sends media keys to the app that played last.
            val key = KEYS[control] ?: return PhoneDone("", if (sessions == null) "Visor has no notification access" else "nothing is playing")
            val audio = context.getSystemService(AudioManager::class.java)
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            note("${control.what}: media key sent")
            return PhoneDone("")
        }
        if (control == MediaControl.SHUFFLE_ON || control == MediaControl.SHUFFLE_OFF) {
            return PhoneDone(label(c.packageName), shuffle(c, control == MediaControl.SHUFFLE_ON))
        }
        val t = c.transportControls
        when (control) {
            MediaControl.PAUSE -> t.pause()
            MediaControl.RESUME -> t.play()
            MediaControl.NEXT -> t.skipToNext()
            MediaControl.PREVIOUS -> t.skipToPrevious()
            MediaControl.STOP -> t.stop()
            MediaControl.RESTART -> t.seekTo(0)
            MediaControl.SHUFFLE_ON, MediaControl.SHUFFLE_OFF -> Unit
        }
        note("${control.what} in ${c.packageName}")
        // An app may take play and stay paused (one that plays only on screen): then it did not work.
        if (control == MediaControl.RESUME && withTimeoutOrNull(RESUME_WAIT_MS) { while (!c.playing()) delay(POLL_MS) } == null) {
            note("${c.packageName} took play and stayed ${c.playbackState?.state}")
            return PhoneDone(label(c.packageName), "${label(c.packageName)} did not start playing")
        }
        return PhoneDone(label(c.packageName))
    }

    override fun nowPlaying(): NowPlaying {
        val sessions = sessions() ?: return NowPlaying(unknown = "Visor has no notification access, so it cannot see what plays")
        val c = sessions.firstOrNull { it.playing() } ?: sessions.firstOrNull() ?: return NowPlaying(unknown = "nothing is playing")
        val m = c.metadata
        return NowPlaying(
            label(c.packageName),
            m?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            (m?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: m?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty(),
            c.playing(),
        )
    }

    /**
     * Shuffle in [c]'s app: the session's own mode, which only the compat controller sets, else the shuffle button it
     * shows in the media controls. Null once the app says it is so, else why not.
     */
    private suspend fun shuffle(c: MediaController, on: Boolean): String? {
        val label = label(c.packageName)
        val compat = withContext(Dispatchers.Main) {
            runCatching { MediaControllerCompat(context, MediaSessionCompat.Token.fromToken(c.sessionToken)) }.getOrNull()
        }
        // The mode is read over a second binder, which comes a moment later.
        if (compat != null) withTimeoutOrNull(SHUFFLE_WAIT_MS) { while (!compat.isSessionReady) delay(POLL_MS) }
        fun mode() = compat?.takeIf { it.isSessionReady }?.shuffleMode ?: PlaybackStateCompat.SHUFFLE_MODE_INVALID
        fun known() = mode() != PlaybackStateCompat.SHUFFLE_MODE_INVALID
        fun isSo() = known() && (mode() != PlaybackStateCompat.SHUFFLE_MODE_NONE) == on
        suspend fun becomesSo() = withTimeoutOrNull(SHUFFLE_WAIT_MS) { while (!isSo()) delay(POLL_MS); true } == true
        fun buttons() = c.playbackState?.customActions.orEmpty()
        note(
            "Shuffle ${if (on) "on" else "off"} in $label: mode ${if (known()) mode().toString() else "not told"}, " +
                "actions ${c.playbackState?.actions?.toString(16)}, buttons ${buttons().map { "${it.action} (${it.name})" }}, queue of ${c.queue?.size ?: 0}",
        )
        if (isSo()) return null
        compat?.transportControls?.setShuffleMode(if (on) PlaybackStateCompat.SHUFFLE_MODE_ALL else PlaybackStateCompat.SHUFFLE_MODE_NONE)
        if (becomesSo()) return null.also { note("$label took the shuffle mode") }
        val button = buttons().firstOrNull { "shuffle" in "${it.action} ${it.name}".lowercase() }
        if (button == null) {
            note("$label did not take the shuffle mode and shows no shuffle button")
            return "$label does not let other apps turn shuffle on or off" + if (c.packageName == Tidal.PACKAGE && on) "; ask to shuffle a playlist by its name instead" else ""
        }
        // The button turns it over, and with no mode to read nothing says which way it stands.
        val looks = buttons().map { "${it.action}${it.name}${it.icon}" }
        c.transportControls.sendCustomAction(button, button.extras)
        val changed = withTimeoutOrNull(SHUFFLE_WAIT_MS) {
            while (!isSo() && (known() || buttons().map { "${it.action}${it.name}${it.icon}" } == looks)) delay(POLL_MS)
            true
        } == true
        note("$label's shuffle button pressed; ${if (isSo()) "shuffle is so" else if (changed) "the button changed" else "nothing changed"}")
        return when {
            isSo() -> null
            changed -> "$label switched shuffle but does not say whether it is on or off now"
            else -> "$label's shuffle button did nothing"
        }
    }

    private fun played(pkg: String, label: String, c: MediaController): PhoneDone {
        prefs.edit().putString(LAST, pkg).apply()
        // It plays, so nothing waits for a tap.
        context.getSystemService(NotificationManager::class.java).cancel(PLAY_ID)
        val d = c.metadata?.description
        val what = listOfNotNull(d?.title, d?.subtitle).filter { it.isNotBlank() }.joinToString(" · ")
        note("$label plays ${what.ifEmpty { "something" }}")
        return PhoneDone(label, playing = what)
    }

    private suspend fun playIn(c: MediaController, query: String): Boolean {
        if (query.isEmpty() && c.playing()) return true
        return startsNew(c) { c.transportControls.playFromSearch(query, Bundle()) }
    }

    /** Runs [start]; true once [c] plays, and plays something else than before if it was playing. */
    private suspend fun startsNew(c: MediaController, start: () -> Unit): Boolean {
        val before = c.item()
        val was = c.playing()
        start()
        return withTimeoutOrNull(PLAY_WAIT_MS) {
            while (!(c.playing() && (!was || c.item() != before))) delay(POLL_MS)
            true
        } == true
    }

    /**
     * Searches [browser], the app's media browser, for [query] and plays the best playable item it finds by its id, on [c];
     * null once it plays, else the step that did not work. Only the compat browser asks a service to search, and the
     * music apps' services are compat ones.
     */
    private suspend fun playFound(label: String, browser: MediaBrowserCompat, c: MediaController, query: String): String? {
        val id = withContext(Dispatchers.Main) {
            withTimeoutOrNull(BROWSE_MS) {
                suspendCancellableCoroutine<String?> { call ->
                    browser.search(query, null, object : MediaBrowserCompat.SearchCallback() {
                        override fun onSearchResult(query: String, extras: Bundle?, items: List<MediaBrowserCompat.MediaItem>) {
                            if (call.isActive) call.resume(chooseMediaSearchMatch(query, items)?.mediaId)
                        }

                        override fun onError(query: String, extras: Bundle?) {
                            if (call.isActive) call.resume(null)
                        }
                    })
                }
            }
        } ?: return "$label's media browser found nothing to play for \"$query\"".also(::note)
        val plays = startsNew(c) { c.transportControls.playFromMediaId(id, Bundle()) }
        return if (plays) null else "$label took the song its search found and did not start it".also(::note)
    }

    private fun browserService(pkg: String): ComponentName? =
        pm.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(pkg), 0).firstOrNull()?.serviceInfo
            ?.let { ComponentName(it.packageName, it.name) }

    /** [pkg]'s media browser service, connected, and a controller for its session; null when there is none or it refuses. */
    private suspend fun browse(pkg: String): Pair<MediaBrowserCompat, MediaController>? {
        val service = browserService(pkg) ?: return null
        // Its callbacks come on the thread that connects, which needs a looper.
        val connected = withContext(Dispatchers.Main) {
            withTimeoutOrNull(BROWSE_MS) {
                suspendCancellableCoroutine<Pair<MediaBrowserCompat, MediaController>?> { call ->
                    lateinit var browser: MediaBrowserCompat
                    browser = MediaBrowserCompat(context, service, object : MediaBrowserCompat.ConnectionCallback() {
                        override fun onConnected() {
                            if (call.isActive) call.resume(browser to MediaController(context, browser.sessionToken.token as MediaSession.Token)) else browser.disconnect()
                        }

                        override fun onConnectionFailed() {
                            if (call.isActive) call.resume(null)
                        }
                    }, null)
                    call.invokeOnCancellation { main.post { browser.disconnect() } }
                    browser.connect()
                }
            }
        }
        if (connected == null) note("${label(pkg)}'s media browser did not let Visor in")
        return connected
    }

    /** The media sessions of the phone's apps, newest first, without the system's own; null without notification access. */
    private fun sessions(): List<MediaController>? = runCatching {
        context.getSystemService(MediaSessionManager::class.java).getActiveSessions(listener)
            .filter { it.packageName != context.packageName && pm.getLaunchIntentForPackage(it.packageName) != null }
    }.getOrNull()

    /** The installed app called [name], among the ones that play media. */
    private fun named(name: String, sessions: List<MediaController>?): String? {
        val want = simple(name)
        val apps = mediaApps(sessions).associateWith { simple(label(it)) }
        return apps.entries.firstOrNull { it.value == want }?.key
            ?: apps.entries.filter { it.value.isNotEmpty() && (want.contains(it.value) || it.value.contains(want)) }.maxByOrNull { it.value.length }?.key
    }

    /** With no app named: the one playing or played last, else the only one there is. */
    private fun chosen(sessions: List<MediaController>?): String? {
        val apps = mediaApps(sessions)
        return sessions?.firstOrNull { it.playing() }?.packageName
            ?: sessions?.firstOrNull()?.packageName
            ?: prefs.getString(LAST, null)?.takeIf { it in apps }
            ?: Tidal.PACKAGE.takeIf { tidal.ready && it in apps }
            ?: apps.singleOrNull()
    }

    /** Apps with a launcher that browse media, play from a search, or have a session now. */
    private fun mediaApps(sessions: List<MediaController>?): Set<String> =
        (pm.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE), 0).map { it.serviceInfo.packageName } +
            pm.queryIntentActivities(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH), 0).map { it.activityInfo.packageName } +
            sessions.orEmpty().map { it.packageName })
            .filter { it != context.packageName && pm.getLaunchIntentForPackage(it) != null }.toSet()

    /** Starts [implicit] when Visor may, and puts it in a notification when it may not or the phone is locked. */
    private fun open(implicit: Intent, id: Int, title: String, named: String): PhoneDone {
        // Explicit, so it opens the app it names and nothing else; with no default, the first that takes it.
        val pkg = implicit.`package` ?: handler(implicit)
            ?: pm.queryIntentActivities(implicit, PackageManager.MATCH_DEFAULT_ONLY).firstOrNull()?.activityInfo?.packageName
            ?: return PhoneDone(named, "no app on the phone opens it")
        val intent = Intent(implicit).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val app = named.ifEmpty { label(pkg) }
        val started = mayOpenApps(context) && runCatching { context.startActivity(intent) }.isSuccess
        if (started && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return PhoneDone(app, opened = true)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return PhoneDone(app, "Visor may not post notifications, and it cannot open $app from the background")
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.meta_ai_title), NotificationManager.IMPORTANCE_HIGH))
        val tap = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(
            id,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_visor)
                .setContentTitle(title)
                .setContentText(app)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build(),
        )
        note("Waiting in a notification: $title")
        return PhoneDone(app, tapToOpen = true)
    }

    /** The app [intent] opens; null when the phone would ask which one. */
    private fun handler(intent: Intent): String? =
        pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.takeIf { it != "android" }

    private fun label(pkg: String): String = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    private fun MediaController.playing() = playbackState?.state == PlaybackState.STATE_PLAYING

    /** What the session holds now, to tell a new item from the old one. */
    private fun MediaController.item(): String? = metadata?.description?.let { it.mediaId ?: it.title?.toString() }

    /** Whether the session takes [action]; one that has not said what it takes is tried anyway. */
    private fun MediaController.takes(action: Long): Boolean = playbackState?.actions?.let { it == 0L || it and action != 0L } ?: true

    private fun note(text: String) {
        _notes.tryEmit(text)
    }

    private companion object {
        const val DIRECTIONS = "https://www.google.com/maps/dir/"
        val MODES = setOf("driving", "walking", "bicycling", "transit")
        val KEYS = mapOf(
            MediaControl.PAUSE to KeyEvent.KEYCODE_MEDIA_PAUSE,
            MediaControl.RESUME to KeyEvent.KEYCODE_MEDIA_PLAY,
            MediaControl.NEXT to KeyEvent.KEYCODE_MEDIA_NEXT,
            MediaControl.PREVIOUS to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            MediaControl.STOP to KeyEvent.KEYCODE_MEDIA_STOP,
        )
        const val SPOTIFY = "com.spotify.music"
        const val CHANNEL = "assistant_actions"
        const val DIRECTIONS_ID = 11
        const val PLAY_ID = 12
        const val LAST = "last_player"
        const val PLAY_WAIT_MS = 6_000L
        const val OPEN_WAIT_MS = 8_000L
        const val POLL_MS = 250L
        const val RESUME_WAIT_MS = 3_000L
        const val SHUFFLE_WAIT_MS = 1_500L
        const val BROWSE_MS = 5_000L

        fun simple(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
    }
}

/** The playable result that best matches [query], else the first playable one. */
private fun chooseMediaSearchMatch(query: String, items: List<MediaBrowserCompat.MediaItem>): MediaBrowserCompat.MediaItem? {
    val playable = items.filter { it.isPlayable }
    val normalizedQuery = normalizeSearchText(query)
    if (normalizedQuery.isEmpty()) return playable.firstOrNull()
    // On a tie the service's own order wins: maxByOrNull keeps the first.
    val best = playable.map { it to scoreMediaSearchMatch(normalizedQuery, it) }.maxByOrNull { it.second }
    return best?.takeIf { it.second > 0 }?.first ?: playable.firstOrNull()
}

private fun scoreMediaSearchMatch(query: String, item: MediaBrowserCompat.MediaItem): Int {
    val desc = item.description ?: return 0
    val title = normalizeSearchText(desc.title?.toString().orEmpty())
    val subtitle = normalizeSearchText(desc.subtitle?.toString().orEmpty())

    val candidates = buildList {
        if (title.isNotEmpty()) add(title)
        if (subtitle.isNotEmpty()) add(subtitle)
        if (title.isNotEmpty() && subtitle.isNotEmpty()) {
            add("$title by $subtitle")
            add("$subtitle by $title")
        }
    }

    var best = 0
    for (candidate in candidates) {
        when {
            candidate == query -> best = maxOf(best, 200)
            candidate.startsWith(query) || query.startsWith(candidate) -> best = maxOf(best, 150)
            candidate.contains(query) || query.contains(candidate) -> best = maxOf(best, 120)
            else -> {
                val queryWords = query.split(' ').filter { it.isNotEmpty() }
                val candidateWords = candidate.split(' ').filter { it.isNotEmpty() }
                val shared = queryWords.count { it in candidateWords }
                if (shared > 0) best = maxOf(best, shared * 25)
            }
        }
    }
    return best
}

// Accents go and every script stays, so "Perché" matches "Perche" and a title in Cyrillic or Japanese still compares.
private fun normalizeSearchText(value: String): String =
    Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD).replace(MARKS, "").replace(NON_WORD, " ").trim()

private val MARKS = Regex("\\p{Mn}+")
private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
