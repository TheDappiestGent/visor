package com.macedonga.visor.phone

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.macedonga.visor.core.identity.KeystoreSealer
import com.macedonga.visor.settings.TidalAccount
import com.macedonga.visor.settings.TidalState
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Something TIDAL plays: [links] open it in the app, the one that starts it first when TIDAL gave one. */
class TidalItem(val id: String, val kind: String, val name: String, val about: String, val links: List<String>, val coverUrl: String, val changed: String)

/**
 * TIDAL's own Web API (openapi.tidal.com/v2) with the wearer's own app's Client ID: search, and their playlists. Sign-in
 * is OAuth with PKCE in the browser, coming back on a loopback port; no secret. The TIDAL app does the playing.
 */
@Singleton
class Tidal @Inject constructor(@ApplicationContext private val context: Context) : TidalAccount {
    private val prefs = context.getSharedPreferences("tidal", Context.MODE_PRIVATE)
    private val sealer = KeystoreSealer(alias = "visor.tidal")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokens = Mutex()
    private val listing = Mutex()
    private var signing: Job? = null

    @Volatile private var access: String? = null
    @Volatile private var accessUntil = 0L
    @Volatile private var listed: List<TidalItem> = emptyList()
    @Volatile private var listedAt = 0L
    private val covers = mutableMapOf<String, ByteArray>()

    private val _notes = MutableSharedFlow<String>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val notes: SharedFlow<String> = _notes.asSharedFlow()

    private val _state = MutableStateFlow(TidalState(signedIn = prefs.contains(REFRESH)))
    override val state: StateFlow<TidalState> = _state.asStateFlow()

    override val redirect: String get() = REDIRECT

    override var clientId: String
        get() = prefs.getString(ID, "").orEmpty()
        set(value) {
            if (value.trim() == clientId) return
            signOut()
            prefs.edit().putString(ID, value.trim()).apply()
        }

    /** The glasses are told Spotify plays when TIDAL does: their music screen may ask only Spotify for playlists. */
    override var asSpotify: Boolean
        get() = prefs.getBoolean(AS_SPOTIFY, false)
        set(value) = prefs.edit().putBoolean(AS_SPOTIFY, value).apply()

    val ready: Boolean get() = clientId.isNotEmpty() && _state.value.signedIn

    /** The package the glasses are told about for [pkg]. */
    fun told(pkg: String): String = if (pkg == PACKAGE && asSpotify) SPOTIFY else pkg

    override fun signIn() {
        val before = signing
        signing = scope.launch {
            before?.cancel()
            before?.join()
            _state.value = TidalState(busy = true)
            val problem = try {
                authorize()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message ?: e::class.simpleName.orEmpty()
            }
            note(if (problem == null) "signed in" else "sign-in failed: $problem")
            _state.value = TidalState(signedIn = problem == null, problem = problem)
            if (problem == null) playlists()
        }
    }

    override fun signOut() {
        signing?.cancel()
        access = null
        listed = emptyList()
        listedAt = 0
        prefs.edit().remove(REFRESH).remove(COUNTRY).apply()
        _state.value = TidalState()
    }

    private suspend fun authorize() = ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1")).use { door ->
        val verifier = secret()
        val state = secret()
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val page = Uri.parse(AUTHORIZE).buildUpon()
            .appendQueryParameter("response_type", "code").appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT).appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("code_challenge", challenge).appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state).build()
        // In a browser: the TIDAL app may claim TIDAL's own addresses.
        val open = Intent(Intent.ACTION_VIEW, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val browser = Intent(open).apply {
            selector = Intent(Intent.ACTION_VIEW, Uri.fromParts("http", "", null)).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        runCatching { context.startActivity(browser) }.onFailure { context.startActivity(open) }
        val back = await(door)
        check(back.getQueryParameter("state") == state) { "the answer was not for this sign-in" }
        back.getQueryParameter("error")?.let { error(listOfNotNull(it, back.getQueryParameter("error_description")).joinToString(": ")) }
        val code = back.getQueryParameter("code") ?: error("no code came back")
        keep(form("grant_type" to "authorization_code", "client_id" to clientId, "code" to code, "code_verifier" to verifier, "redirect_uri" to REDIRECT))
        val country = runCatching { get("/users/me").getJSONObject("data").getJSONObject("attributes").getString("country") }
            .onFailure { note("no country: ${it.message}") }.getOrNull()
        prefs.edit().putString(COUNTRY, country).apply()
    }

    /** The address the browser comes back to, once it does. */
    private suspend fun await(door: ServerSocket): Uri = withContext(Dispatchers.IO) {
        door.soTimeout = 1_000
        val until = System.currentTimeMillis() + SIGN_IN_MS
        while (System.currentTimeMillis() < until) {
            ensureActive()
            val target = try {
                door.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val line = runCatching { socket.getInputStream().bufferedReader().readLine() }.getOrNull().orEmpty()
                    runCatching { socket.getOutputStream().write(ANSWER.toByteArray()) }
                    line.split(' ').getOrNull(1).orEmpty()
                }
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (target.startsWith("/callback")) return@withContext Uri.parse("http://127.0.0.1:$PORT$target")
        }
        error("no answer from the browser")
    }

    /** The wearer's playlist called [query], else TIDAL's best hit for it; null when there is none, or no answer. */
    suspend fun find(query: String): TidalItem? {
        val words = simple(query)
        val bare = words.split(' ').filter { it !in PLAYLIST_WORDS }.joinToString(" ")
        val wantsList = "playlist" in words
        if (bare.isNotEmpty()) {
            val own = playlists()
            (own.firstOrNull { simple(it.name) == bare || simple(it.name) == words } ?: own.takeIf { wantsList }?.firstOrNull { bare in simple(it.name) })?.let {
                note("found among your playlists")
                return it
            }
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val doc = get("/searchResults", "filter[query]" to query.take(QUERY_MAX), "include" to "topHits,tracks", "countryCode" to country())
                val found = included(doc)
                val relations = doc.getJSONArray("data").optJSONObject(0)?.optJSONObject("relationships")
                val hits = listOf("topHits", "tracks").flatMap { ids(relations?.optJSONObject(it)) }.mapNotNull { found[it] }.mapNotNull { item(it, found) }
                val kind = when {
                    wantsList -> "playlists"
                    "album" in words -> "albums"
                    // "Walk by Pantera" is the song, whatever else its words find.
                    " by " in words -> "tracks"
                    else -> null
                }
                (hits.firstOrNull { it.kind == kind } ?: hits.firstOrNull()).also {
                    note(if (it == null) "nothing found for \"$query\"" else "found ${it.kind} \"${it.name}\" for \"$query\"")
                }
            }.onFailure { note("search failed: ${it.message}") }.getOrNull()
        }
    }

    /** The wearer's playlists, their own and the ones they follow, the last changed first; kept for a while. */
    suspend fun playlists(): List<TidalItem> = listing.withLock {
        if (!ready) return emptyList()
        if (System.currentTimeMillis() - listedAt < KEEP_MS) return listed
        withContext(Dispatchers.IO) {
            val own = read("own playlists") {
                val doc = get("/playlists", "filter[owners.id]" to "me", "include" to "coverArt", "sort" to "-lastModifiedAt", "countryCode" to country())
                val found = included(doc)
                doc.getJSONArray("data").let { a -> (0 until a.length()).map(a::getJSONObject) }.mapNotNull { item(it, found) }
            }
            val followed = read("followed playlists") {
                val doc = get("/userCollectionPlaylists/me/relationships/items", "include" to "items.coverArt", "sort" to "-lastModifiedAt")
                val found = included(doc)
                ids(doc).mapNotNull { found[it] }.mapNotNull { item(it, found) }.filter { it.kind == "playlists" }
            }
            if (own != null || followed != null) {
                listed = (own.orEmpty() + followed.orEmpty()).distinctBy { it.id }.filter { it.name != MIX }.sortedByDescending { it.changed }
                listedAt = System.currentTimeMillis()
                note("${own?.size ?: "no answer for"} own playlists, ${followed?.size ?: "no answer for"} followed")
            }
        }
        listed
    }

    /**
     * [item]'s tracks in another order, as a playlist TIDAL can start: its app lets no other app shuffle. Visor keeps one
     * such playlist in the account, a new one each time, as the app may remember the old one's tracks. Throws the reason
     * there is none.
     */
    suspend fun shuffled(item: TidalItem): TidalItem = withContext(Dispatchers.IO) {
        if (item.kind != "playlists" && item.kind != "albums") error("only a playlist or an album can be shuffled")
        val tracks = mutableListOf<JSONObject>()
        var cursor: String? = null
        do {
            val page = listOfNotNull("countryCode" to country(), cursor?.let { "page[cursor]" to it })
            val doc = get("/${item.kind}/${item.id}/relationships/items", *page.toTypedArray())
            val data = doc.getJSONArray("data")
            for (i in 0 until data.length()) data.getJSONObject(i).let { tracks += JSONObject().put("type", it.getString("type")).put("id", it.getString("id")) }
            val next = doc.optJSONObject("links")?.optString("next").orEmpty()
            cursor = if (next.isEmpty() || data.length() == 0) null else Uri.parse(API + next).getQueryParameter("page[cursor]")
        } while (cursor != null && tracks.size < MIX_MAX)
        if (tracks.isEmpty()) error("TIDAL gave no tracks for it")
        tracks.shuffle()
        val attributes = JSONObject().put("name", MIX).put("description", item.name.take(NAME_MAX)).put("accessType", "UNLISTED")
        val made = send("POST", "/playlists", JSONObject().put("data", JSONObject().put("type", "playlists").put("attributes", attributes))).getJSONObject("data")
        val old = prefs.getString(MIX_ID, null)
        prefs.edit().putString(MIX_ID, made.getString("id")).apply()
        for (some in tracks.chunked(ADD_MAX)) {
            send("POST", "/playlists/${made.getString("id")}/relationships/items", JSONObject().put("data", JSONArray(some)))
        }
        note("shuffled ${tracks.size} tracks of \"${item.name}\"")
        // Only ever the one Visor made before.
        if (old != null) runCatching { send("DELETE", "/playlists/$old", null) }.onFailure { note("the last shuffled playlist stayed: ${it.message}") }
        // Asked for again: the link that starts it may come only with its tracks.
        val whole = runCatching { get("/playlists/${made.getString("id")}", "countryCode" to country()).getJSONObject("data") }.getOrDefault(made)
        item(whole, emptyMap()) ?: error("TIDAL's answer has no playlist")
    }

    private suspend fun read(what: String, from: suspend () -> List<TidalItem>): List<TidalItem>? =
        runCatching { from() }.onFailure { note("$what: ${it.message}") }.getOrNull()

    /** The playlist a message from the glasses names, by the id in its link. */
    fun named(payload: String): TidalItem? = if (payload.isEmpty()) null else listed.firstOrNull { it.id in payload }

    /** [item]'s cover as a JPEG small enough for one message to the glasses, or null. */
    suspend fun cover(item: TidalItem): ByteArray? = withContext(Dispatchers.IO) {
        synchronized(covers) { covers[item.coverUrl] }?.let { return@withContext it }
        if (!item.coverUrl.startsWith("https://")) return@withContext null
        runCatching {
            val http = URL(item.coverUrl).openConnection() as HttpURLConnection
            http.connectTimeout = TIMEOUT_MS
            http.readTimeout = TIMEOUT_MS
            val whole = try {
                http.inputStream.use(BitmapFactory::decodeStream)
            } finally {
                http.disconnect()
            } ?: error("not a picture")
            val small = Bitmap.createScaledBitmap(whole, COVER_SIDE, COVER_SIDE, true)
            var quality = 80
            var jpeg: ByteArray
            do {
                jpeg = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
                quality -= 15
            } while (jpeg.size > COVER_BYTES && quality > 0)
            jpeg.takeIf { it.size <= COVER_BYTES }?.also { synchronized(covers) { covers[item.coverUrl] = it } }
        }.onFailure { note("a cover failed: ${it.message}") }.getOrNull()
    }

    // --- the API: JSON:API documents ----------------------------------------

    private fun included(doc: JSONObject): Map<String, JSONObject> {
        val all = doc.optJSONArray("included") ?: return emptyMap()
        return (0 until all.length()).map(all::getJSONObject).associateBy(::key)
    }

    private fun key(o: JSONObject) = o.optString("type") + "/" + o.optString("id")

    private fun ids(relation: JSONObject?): List<String> {
        val data = relation?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).map { key(data.getJSONObject(it)) }
    }

    private fun item(o: JSONObject, found: Map<String, JSONObject>): TidalItem? {
        val kind = o.optString("type")
        val page = PAGES[kind] ?: return null
        val a = o.optJSONObject("attributes") ?: return null
        val id = o.getString("id")
        val external = a.optJSONArray("externalLinks")
        val starts = external?.let { l -> (0 until l.length()).map(l::getJSONObject) }.orEmpty()
            .filter { it.optJSONObject("meta")?.optString("type") == AUTOPLAY }.map { it.optString("href") }
        val files = ids(o.optJSONObject("relationships")?.optJSONObject("coverArt")).firstNotNullOfOrNull { found[it] }
            ?.optJSONObject("attributes")?.optJSONArray("files")
        val cover = files?.let { f -> (0 until f.length()).map(f::getJSONObject) }.orEmpty()
            .map { (it.optJSONObject("meta")?.optInt("width") ?: 0) to it.optString("href") }.sortedBy { it.first }
        val tracks = a.optInt("numberOfItems")
        return TidalItem(
            id, kind,
            name = a.optString("title").ifEmpty { a.optString("name") },
            about = if (kind == "playlists" && tracks > 0) "TIDAL · $tracks" else "TIDAL",
            links = starts + "https://tidal.com/$page/$id",
            coverUrl = (cover.firstOrNull { it.first >= COVER_SIDE } ?: cover.lastOrNull())?.second.orEmpty(),
            changed = a.optString("lastModifiedAt"),
        )
    }

    private fun country(): String = prefs.getString(COUNTRY, null) ?: Locale.getDefault().country.ifEmpty { "US" }

    private suspend fun get(path: String, vararg query: Pair<String, String>): JSONObject {
        val url = Uri.parse(API + path).buildUpon().apply { query.forEach { (k, v) -> appendQueryParameter(k, v) } }.build().toString()
        val first = bearer()
        val (code, text) = http("GET", url, first)
        if (code == 401) {
            // Refused before its time: a new token, once.
            if (access == first) access = null
            return answer(http("GET", url, bearer()))
        }
        return answer(code to text)
    }

    /** A change to the account; one TIDAL refuses for want of the permission says what to do. */
    private suspend fun send(method: String, path: String, body: JSONObject?): JSONObject {
        val got = http(method, API + path, bearer(), json = body?.toString())
        if (got.first == 401 || got.first == 403) {
            note("$method $path answered ${got.first}: ${got.second.take(200)}")
            error("TIDAL does not let Visor make playlists; sign out of TIDAL in Visor and in again to allow it")
        }
        return answer(got)
    }

    private fun answer(got: Pair<Int, String>): JSONObject {
        if (got.first !in 200..299) error("TIDAL answered ${got.first}: ${got.second.take(200)}")
        return if (got.second.isBlank()) JSONObject() else JSONObject(got.second)
    }

    private suspend fun bearer(): String = tokens.withLock {
        access?.takeIf { System.currentTimeMillis() < accessUntil }?.let { return it }
        val refresh = prefs.getString(REFRESH, null)?.let { runCatching { sealer.unseal(Base64.decode(it, Base64.NO_WRAP)).decodeToString() }.getOrNull() }
            ?: error("not signed in to TIDAL")
        val (code, text) = http("POST", TOKEN, null, listOf("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to refresh))
        if (code == 400 || code == 401) {
            note("the sign-in ran out ($code)")
            prefs.edit().remove(REFRESH).apply()
            _state.value = TidalState(problem = "TIDAL answered $code")
        }
        keep(answer(code to text))
    }

    private fun form(vararg fields: Pair<String, String>): JSONObject = answer(http("POST", TOKEN, null, fields.toList()))

    private fun keep(t: JSONObject): String {
        val fresh = t.getString("access_token")
        accessUntil = System.currentTimeMillis() + t.optLong("expires_in", 3600) * 1000 - EARLY_MS
        access = fresh
        // A refresh may bring no new refresh token: the old one stays.
        t.optString("refresh_token").takeIf { it.isNotEmpty() }?.let {
            prefs.edit().putString(REFRESH, Base64.encodeToString(sealer.seal(it.toByteArray()), Base64.NO_WRAP)).apply()
        }
        return fresh
    }

    private fun http(method: String, url: String, bearer: String?, form: List<Pair<String, String>>? = null, json: String? = null): Pair<Int, String> {
        val http = URL(url).openConnection() as HttpURLConnection
        try {
            http.requestMethod = method
            http.connectTimeout = TIMEOUT_MS
            http.readTimeout = TIMEOUT_MS
            if (bearer != null) {
                http.setRequestProperty("Authorization", "Bearer $bearer")
                http.setRequestProperty("Accept", "application/vnd.api+json")
            }
            if (form != null) {
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                http.outputStream.use { out -> out.write(form.joinToString("&") { (k, v) -> "$k=${Uri.encode(v)}" }.toByteArray()) }
            }
            if (json != null) {
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/vnd.api+json")
                http.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = http.responseCode
            return code to (if (code in 200..299) http.inputStream else http.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        } finally {
            http.disconnect()
        }
    }

    private fun note(text: String) {
        _notes.tryEmit(text)
    }

    companion object {
        const val PACKAGE = "com.aspiro.tidal"
        private const val SPOTIFY = "com.spotify.music"
        private const val API = "https://openapi.tidal.com/v2"
        private const val AUTHORIZE = "https://login.tidal.com/authorize"
        private const val TOKEN = "https://auth.tidal.com/v1/oauth2/token"
        private const val SCOPES = "user.read search.read playlists.read playlists.write collection.read"
        private const val PORT = 8765
        private const val REDIRECT = "http://127.0.0.1:$PORT/callback"
        private const val AUTOPLAY = "TIDAL_AUTOPLAY_ANDROID"
        private const val ID = "client_id"
        private const val REFRESH = "refresh"
        private const val COUNTRY = "country"
        private const val AS_SPOTIFY = "as_spotify"
        private const val TIMEOUT_MS = 8_000
        private const val EARLY_MS = 60_000L
        private const val SIGN_IN_MS = 5 * 60_000L
        private const val KEEP_MS = 10 * 60_000L
        private const val QUERY_MAX = 256
        private const val NAME_MAX = 250
        // The playlist Visor keeps for shuffling, and how much goes in it: TIDAL gives and takes a page at a time.
        private const val MIX = "Visor shuffle"
        private const val MIX_ID = "mix"
        private const val MIX_MAX = 200
        private const val ADD_MAX = 50
        private const val COVER_SIDE = 160
        // As base64 in one DataX message of 16383 bytes, beside the link.
        private const val COVER_BYTES = 11_000
        private val PAGES = mapOf("tracks" to "track", "albums" to "album", "playlists" to "playlist", "artists" to "artist")
        private val PLAYLIST_WORDS = setOf("my", "playlist", "the")
        private val ANSWER = "<!doctype html><meta name=viewport content=\"width=device-width\"><body style=\"font:18px sans-serif;padding:2em\">You can go back to Visor."
            .let { "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${it.length}\r\nConnection: close\r\n\r\n$it" }

        private fun secret() = base64Url(ByteArray(32).also(SecureRandom()::nextBytes))
        private fun base64Url(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        private fun simple(text: String) = text.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }
}
