package com.sen0413.ultimatewidget.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.sen0413.ultimatewidget.dap.CoverTrim
import com.sen0413.ultimatewidget.dap.DapCover
import com.sen0413.ultimatewidget.dap.DapOffline
import com.sen0413.ultimatewidget.dap.Mp3Fetcher
import com.sen0413.ultimatewidget.data.ArtLoader
import com.sen0413.ultimatewidget.data.ArtStore
import com.sen0413.ultimatewidget.data.LocalTrack
import com.sen0413.ultimatewidget.data.Playlist
import com.sen0413.ultimatewidget.data.RepeatMode
import com.sen0413.ultimatewidget.hub.HubController
import com.sen0413.ultimatewidget.hub.HubState
import com.sen0413.ultimatewidget.hub.SourceKind
import com.sen0413.ultimatewidget.ui.kit.Appearance
import com.sen0413.ultimatewidget.visualizer.VisualizerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import kotlin.math.roundToInt

/**
 * The "DAP" appearance: the app looks and works like the DAP music player's own screen.
 * The player's interface (the same page as its preview, menus, themes, visualizers, games
 * and the cheat code included) runs in a WebView; the phone feeds it the real library,
 * playlists, the playing song, its cover and the live spectrum. Buttons and a wheel under
 * the screen stand in for the device's controls.
 */
class DeviceActivity : Activity() {
    private lateinit var web: WebView
    private var scope: CoroutineScope? = null
    private var pageReady = false
    private var backCallback: OnBackInvokedCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var askedPermissions = false

    /** What the page was last given, in the same order, so its indexes can be played. */
    private var sentLists: List<Playlist> = emptyList()
    private var sentLibrary: List<LocalTrack> = emptyList()

    /** Offline mode (set on the player's settings screen): only the songs sent to the player, from this phone's copies. */
    private var offline = false
    private var sentOffline: List<DapOffline.OfflineList> = emptyList()
    private var sentOfflineLib: List<LocalTrack> = emptyList()

    /** List covers the page asks for one by one (https://dap.local/cover/<gen>/<kind>/<a>/<b>); gen changes with each list send. */
    @Volatile private var listGen = 0
    private val listCovers = android.util.LruCache<String, ByteArray>(300)
    private var lastState: HubState? = null
    private var coverKey: Any? = null
    private var coverSent = false

    /** A new song whose cover is still loading is held back briefly, so it arrives with its picture. */
    private var sentTrackKey: String? = null
    private var artWaitKey: String? = null
    private var artWaitSince = 0L
    private var prefetchedFor: String? = null

    /** The record game ("Plak"): what was playing when its song picker opened, to resume on exit. */
    private class Resume(
        val playlistId: Long?,
        val external: Boolean,
        val mediaUri: String?,
        val title: String,
        val artist: String,
        val positionMs: Long,
    )
    private var resume: Resume? = null
    private var duckRequest: AudioFocusRequest? = null
    private val unduck = Runnable {
        duckRequest?.let { (getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Appearance.load(this)
        drawEdgeToEdge()
        offline = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_OFFLINE, false)

        web = WebView(this).apply {
            setBackgroundColor(BACKGROUND)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    pageReady = true
                    sendEverything()
                }

                /** https://dap.local/mp3/<video id>: a song sent to the player, read by the rhythm game to map it. */
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url
                    if (url.host != SONG_HOST) return null
                    if (url.pathSegments.firstOrNull() == "cover") return coverResponse(url.pathSegments)
                    val id = url.pathSegments.takeIf { it.size == 2 && it[0] == "mp3" }?.get(1)
                    val file = id?.let { DapOffline.file(this@DeviceActivity, it) }
                    val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store")
                    return if (file != null) {
                        WebResourceResponse("audio/mpeg", null, 200, "OK", headers + ("Content-Length" to file.length().toString()), FileInputStream(file))
                    } else {
                        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, "".byteInputStream())
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: WebChromeClient.FileChooserParams,
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = filePathCallback
                    val intent = fileChooserParams.createIntent().apply {
                        if (fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    return runCatching { startActivityForResult(intent, REQUEST_FILE) }
                        .map { true }
                        .getOrElse {
                            fileCallback = null
                            false
                        }
                }
            }
            addJavascriptInterface(PageBridge(), "Android")
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(BACKGROUND)
            addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val (top, bottom) = systemBarInsets(insets)
            view.setPadding(0, top, 0, bottom)
            insets
        }
        setContentView(root)
        registerBackHandling()
        web.loadUrl(PAGE)
    }

    override fun onStart() {
        super.onStart()
        HubController.onScreenVisible(true)
        val s = MainScope()
        scope = s
        s.launch { HubController.state.collect { sendState(it) } }
        s.launch { VisualizerEngine.bars.collect { sendBars(it) } }
        s.launch { HubController.library.tracks.collect { sendLists() } }
        s.launch { HubController.playlists.playlists.collect { sendLists() } }
        s.launch {
            // Battery level for the status bar; the position keeps the page's clock honest.
            while (true) {
                delay(30_000)
                lastState?.let { sendState(it) }
            }
        }
        askPermissionsOnce()
    }

    override fun onResume() {
        super.onResume()
        // The look was switched back to Night or Glass in the regular screens.
        Appearance.load(this)
        if (!Appearance.device) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        HubController.refresh()
        web.onResume()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    override fun onStop() {
        scope?.cancel()
        scope = null
        HubController.onScreenVisible(false)
        super.onStop()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        }
        web.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- page → phone

    /** Called by the page's script (on a background thread). */
    private inner class PageBridge {
        @JavascriptInterface
        fun ready() = runOnUiThread { sendEverything() }

        @JavascriptInterface
        fun playPause() = runOnUiThread { HubController.scope.launch { HubController.playPause() } }

        @JavascriptInterface
        fun next() = runOnUiThread { HubController.scope.launch { HubController.next() } }

        @JavascriptInterface
        fun prev() = runOnUiThread { HubController.scope.launch { HubController.previous() } }

        /** kind "pl": [a] = playlist index, [b] = song index; kind "lib": [a] = song index. */
        @JavascriptInterface
        fun play(kind: String, a: Int, b: Int) = runOnUiThread { playFromPage(kind, a, b) }

        /** 0..100, from the wheel on the Now Playing screen. */
        @JavascriptInterface
        fun vol(percent: Int) = runOnUiThread {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent.coerceIn(0, 100) * max / 100f).roundToInt(), 0)
        }

        /** Record game: its song picker opened. Remembers what was playing and pauses it. */
        @JavascriptInterface
        fun gameEnter() = runOnUiThread {
            val st = HubController.state.value
            val cur = st.current
            val track = cur.track
            resume = if (cur.isPlaying && track != null) Resume(
                playlistId = st.session?.playlistId,
                external = st.active == SourceKind.EXTERNAL,
                mediaUri = track.mediaUri,
                title = track.title,
                artist = track.artist,
                positionMs = cur.positionAt(SystemClock.elapsedRealtime()),
            ) else null
            if (cur.isPlaying) HubController.scope.launch { HubController.setPlaying(false) }
        }

        /** Record game: plays the chosen song from the start. */
        @JavascriptInterface
        fun gamePlay(kind: String, a: Int, b: Int) = runOnUiThread { playFromPage(kind, a, b) }

        /** Shuffle and repeat set on the player's own settings screen: the phone's player follows. */
        @JavascriptInterface
        fun modes(shuffle: Int, repeat: Int) = runOnUiThread {
            val want = when (repeat) { 0 -> RepeatMode.OFF; 2 -> RepeatMode.ONE; else -> RepeatMode.ALL }
            HubController.scope.launch {
                if (HubController.state.value.shuffle != (shuffle == 1)) HubController.toggleShuffle()
                var n = 0
                while (HubController.state.value.repeat != want && n++ < 3) HubController.cycleRepeat()
            }
        }

        /** Missed note in the rhythm game: the music dips for a moment, like in rhythm games.
         *  A short "may duck" audio focus makes the system lower whatever is playing, then it comes back. */
        @JavascriptInterface
        fun duck() = runOnUiThread {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val req = duckRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .build().also { duckRequest = it }
            am.requestAudioFocus(req)
            web.removeCallbacks(unduck)
            web.postDelayed(unduck, 140)
        }

        /** Seeking with the wheel while PLAY is held: the phone's player jumps there. */
        @JavascriptInterface
        fun seek(ms: Int) = runOnUiThread {
            HubController.scope.launch { HubController.seekTo(ms.coerceAtLeast(0).toLong()) }
        }

        /** Record game: the game ended or was left, so its song stops. */
        @JavascriptInterface
        fun gameStop() = runOnUiThread {
            HubController.scope.launch { if (HubController.state.value.current.isPlaying) HubController.setPlaying(false) }
        }

        /** Record game: the picker was closed. What played before continues where it was. */
        @JavascriptInterface
        fun gameExit() = runOnUiThread {
            val r = resume
            resume = null
            HubController.scope.launch {
                if (HubController.state.value.current.isPlaying) HubController.setPlaying(false)
                if (r != null) resumePlayback(r)
            }
        }

        /** Offline mode switched on the player's settings screen (also sent once when the page starts). */
        @JavascriptInterface
        fun offline(on: Int) = runOnUiThread {
            val want = on == 1
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_OFFLINE, want).apply()
            if (want != offline) {
                offline = want
                sendLists()
            }
        }

        /** Rhythm game: the map saved for a sent song ("" when there is none yet). */
        @JavascriptInterface
        fun mapLoad(videoId: String): String = DapOffline.loadMap(this@DeviceActivity, videoId)

        @JavascriptInterface
        fun mapSave(videoId: String, data: String) = DapOffline.saveMap(this@DeviceActivity, videoId, data)

        @JavascriptInterface
        fun tick() = runOnUiThread { web.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }

        /** Opens the regular app screens (Setup lets the user switch the look back). */
        @JavascriptInterface
        fun openApp() = runOnUiThread {
            startActivity(Intent(this@DeviceActivity, MainActivity::class.java).putExtra(MainActivity.EXTRA_CLASSIC, true))
        }
    }

    private suspend fun resumePlayback(r: Resume) {
        val st = HubController.state.value
        val now = st.current.track
        val same = now != null && now.title == r.title && now.artist == r.artist &&
            (st.active == SourceKind.EXTERNAL) == r.external
        when {
            same -> {   // still the same song (the game did not play anything else): just continue
                HubController.seekTo(r.positionMs)
                HubController.setPlaying(true)
            }
            r.external -> {   // the other app was paused, not replaced: switch back and play
                if (st.active == SourceKind.LOCAL && st.external != null) HubController.switchSource()
                HubController.setPlaying(true)
            }
            r.playlistId != null -> {
                val list = HubController.playlists.playlists.value.firstOrNull { it.id == r.playlistId } ?: return
                val idx = list.entries.indexOfFirst { it.title == r.title && it.artist == r.artist }
                HubController.playPlaylist(list, idx)
                waitFor(r)
                HubController.seekTo(r.positionMs)
            }
            r.mediaUri?.startsWith("file:") == true -> {   // an offline song: back to its list where it was
                val idx = sentOfflineLib.indexOfFirst { it.uri == r.mediaUri }
                if (idx >= 0) HubController.playLibrary(sentOfflineLib, idx, r.positionMs) else HubController.setPlaying(true)
            }
            else -> {
                val lib = HubController.library.tracks.value
                var idx = if (r.mediaUri != null) lib.indexOfFirst { it.uri == r.mediaUri } else -1
                if (idx < 0) idx = lib.indexOfFirst { it.title == r.title && it.artist == r.artist }
                if (idx >= 0) HubController.playLibrary(lib, idx, r.positionMs) else HubController.setPlaying(true)
            }
        }
    }

    /** Waits (up to 5 s) until the song to resume is the one playing, so seeking lands on it. */
    private suspend fun waitFor(r: Resume) {
        repeat(25) {
            val t = HubController.state.value.current.track
            if (t != null && t.title == r.title && HubController.state.value.current.isPlaying) return
            delay(200)
        }
    }

    private fun playFromPage(kind: String, a: Int, b: Int) {
        if (offline) {   // the phone's copies, played by our own player
            HubController.scope.launch {
                when (kind) {
                    "pl" -> sentOffline.getOrNull(a)?.let { list ->
                        if (b in list.songs.indices) HubController.playLibrary(list.songs.map { it.track }, b)
                    }
                    "lib" -> if (a in sentOfflineLib.indices) HubController.playLibrary(sentOfflineLib, a)
                }
            }
            return
        }
        HubController.scope.launch {
            when (kind) {
                "pl" -> sentLists.getOrNull(a)?.let { list ->
                    if (b in list.entries.indices) HubController.playPlaylist(list, b)
                }
                "lib" -> if (a in sentLibrary.indices) HubController.playLibrary(sentLibrary, a)
            }
        }
    }

    // ---------------------------------------------------------------- phone → page

    private fun sendEverything() {
        if (!pageReady) return
        sendLists()
        coverSent = false
        (lastState ?: HubController.state.value).let { sendState(it) }
    }

    private fun sendLists() {
        if (!pageReady) return
        if (offline) {
            val playlists = HubController.playlists.playlists.value
            HubController.scope.launch {
                val lists = withContext(Dispatchers.IO) { DapOffline.lists(this@DeviceActivity, playlists) }
                if (offline && pageReady) sendOfflineLists(lists)
            }
            return
        }
        val lists = HubController.playlists.playlists.value.filter { it.entries.isNotEmpty() }
        val library = HubController.library.tracks.value
        sentLists = lists
        sentLibrary = library
        listGen++
        val pls = JSONArray()
        for (list in lists) {
            val songs = JSONArray()
            for (e in list.entries) songs.put(song(e.title, e.artist, e.durationMs))
            val sources = list.entries.map { it.sourceLabel }.filter { it.isNotBlank() }.distinct()
            pls.put(JSONObject().apply {
                put("n", list.name)
                put("src", sources.take(2).joinToString(" + "))
                put("tr", songs)
                put("cov", DapCover.hasOwnCover(list))
            })
        }
        val lib = JSONArray()
        for (t in library) lib.put(song(t.title, t.artist, t.durationMs))
        call("DAPB.lib", JSONObject().put("pls", pls).put("lib", lib).put("gen", listGen).toString())
    }

    /** Offline: the playlists cut down to the songs on this phone; each song carries its video id ("v") for the game. */
    private fun sendOfflineLists(lists: List<DapOffline.OfflineList>) {
        val library = DapOffline.library(lists)
        sentOffline = lists
        sentOfflineLib = library.map { it.track }
        listGen++
        val pls = JSONArray()
        for (list in lists) {
            val songs = JSONArray()
            for (s in list.songs) songs.put(song(s.track.title, s.track.artist, s.track.durationMs).put("v", s.videoId))
            pls.put(JSONObject().put("n", list.name).put("src", "Cihaza gönderilenler").put("tr", songs).put("cov", DapCover.hasOwnCover(list.source)))
        }
        val lib = JSONArray()
        for (s in library) lib.put(song(s.track.title, s.track.artist, s.track.durationMs).put("v", s.videoId))
        call("DAPB.lib", JSONObject().put("pls", pls).put("lib", lib).put("off", true).put("gen", listGen).toString())
    }

    private fun song(title: String, artist: String, durationMs: Long) = JSONObject().apply {
        put("t", title)
        put("a", artist)
        put("d", durationMs / 1000L)
    }

    private fun sendState(state: HubState) {
        lastState = state
        if (!pageReady) return
        val source = state.current
        val track = source.track

        val trackKey = track?.let { "${it.title}|${it.artist}|${it.mediaId ?: it.mediaUri ?: ""}" }
        if (track != null && state.active == SourceKind.LOCAL) prefetchNeighbours(track.mediaUri)
        if (track != null && trackKey != sentTrackKey && track.art == null && track.coverRes == 0 && state.active == SourceKind.LOCAL) {
            val nowMs = SystemClock.elapsedRealtime()
            if (artWaitKey != trackKey) {
                artWaitKey = trackKey
                artWaitSince = nowMs
                web.postDelayed({ if (artWaitKey == trackKey) { artWaitKey = null; lastState?.let { sendState(it) } } }, ART_WAIT_MS + 20)
            }
            if (nowMs - artWaitSince < ART_WAIT_MS) return
        }
        artWaitKey = null
        sentTrackKey = trackKey

        // The cover goes first, so the new song arrives with its picture.
        val key: Any? = track?.art ?: track?.coverRes?.takeIf { it != 0 }
        if (!coverSent || key != coverKey) {
            coverSent = true
            coverKey = key
            call("DAPB.cover", coverUrl(track?.art, track?.coverRes ?: 0)?.let { JSONObject.quote(it) } ?: "null")
        }

        val session = state.session
        val o = JSONObject()
        o.put("has", track != null)
        if (track != null) {
            o.put("t", track.title)
            o.put("a", track.artist)
            o.put("d", track.durationMs / 1000.0)
            o.put("key", "${track.title}|${track.artist}|${track.mediaId ?: track.mediaUri ?: ""}")
        }
        o.put("pos", source.positionAt(SystemClock.elapsedRealtime()).coerceAtLeast(0L) / 1000.0)
        o.put("playing", source.isPlaying)
        o.put("pl", session?.name ?: source.appLabel)
        o.put("i", (session?.index ?: state.queueIndex).coerceAtLeast(0))
        o.put("n", session?.queue?.size ?: state.queue.size)
        o.put("vol", volumePercent())
        o.put("shuffle", state.shuffle)
        o.put("repeat", when (state.repeat) { RepeatMode.OFF -> 0; RepeatMode.ALL -> 1; RepeatMode.ONE -> 2 })
        batteryPercent()?.let { o.put("batt", it) }
        call("DAPB.state", o.toString())
    }

    /** A list row's cover as a small JPEG (trimmed, square), or 404 when the song has no cover of its own. Runs off the main thread. */
    private fun coverResponse(seg: List<String>): WebResourceResponse {
        val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store")
        val gen = seg.getOrNull(1)?.toIntOrNull()
        val kind = seg.getOrNull(2)
        val a = seg.getOrNull(3)?.toIntOrNull()
        val b = seg.getOrNull(4)?.toIntOrNull() ?: 0
        val key = "$gen/$kind/$a/$b"
        val bytes = if (gen == listGen && kind != null && a != null) {
            listCovers.get(key) ?: runCatching { listCover(kind, a, b) }.getOrNull()?.let { bmp ->
                val out = ByteArrayOutputStream()
                // a playlist's own cover is already square and drawn as the user chose it: no trimming
                (if (kind == "plc") Bitmap.createScaledBitmap(bmp, LIST_COVER, LIST_COVER, true) else CoverTrim.square(bmp, LIST_COVER)).compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.toByteArray().also { listCovers.put(key, it) }
            }
        } else null
        return if (bytes != null) WebResourceResponse("image/jpeg", null, 200, "OK", headers, bytes.inputStream())
        else WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, "".byteInputStream())
    }

    /** The cover of a song in the lists sent to the page: its file's art, a sent song's kept cover, or its matched video's thumbnail. */
    private fun listCover(kind: String, a: Int, b: Int): Bitmap? {
        val ctx = applicationContext
        if (kind == "plc") {
            val list = (if (offline) sentOffline.getOrNull(a)?.source else sentLists.getOrNull(a)) ?: return null
            return DapCover.ownCover(ctx, list)
        }
        if (offline) {
            val t = if (kind == "pl") sentOffline.getOrNull(a)?.songs?.getOrNull(b)?.track else sentOfflineLib.getOrNull(a)
            val path = t?.uri?.let { Uri.parse(it).path } ?: return null
            return DapCover.appArt(ctx, java.io.File(path))
        }
        if (kind == "lib") {
            val t = sentLibrary.getOrNull(a) ?: return null
            return runBlocking { ArtStore.load(ctx, t.title, t.artist) }
                ?: t.artUri?.let { runBlocking { ArtLoader.loadReal(ctx, it) } }
        }
        val e = sentLists.getOrNull(a)?.entries?.getOrNull(b) ?: return null
        runBlocking { ArtStore.load(ctx, e.title, e.artist) }?.let { return it }   // the cover the app keeps for this song
        if (e.isLocal) {
            val art = e.mediaUri?.let { uri -> sentLibrary.firstOrNull { it.uri == uri }?.artUri } ?: return null
            return runBlocking { ArtLoader.loadReal(ctx, art) }
        }
        val id = DapOffline.videoFor(ctx, e.title, e.artist, e.mediaId) ?: return null
        return DapCover.appArt(ctx, Mp3Fetcher.fileFor(ctx, id))
    }

    /** Offline mode: loads the covers of the songs around the playing one, so skipping shows them at once. */
    private fun prefetchNeighbours(uri: String?) {
        if (!offline || uri == null || !uri.startsWith("file:") || prefetchedFor == uri) return
        prefetchedFor = uri
        val list = sentOffline.firstOrNull { l -> l.songs.any { it.track.uri == uri } }?.songs?.map { it.track } ?: sentOfflineLib
        val i = list.indexOfFirst { it.uri == uri }
        if (i < 0) return
        val around = listOf(i + 1, i - 1, i + 2).mapNotNull { list.getOrNull(it) }
        HubController.scope.launch {
            for (t in around) if (ArtLoader.cached(t.uri) == null) ArtLoader.load(applicationContext, t.uri, "${t.title}|${t.artist}")
        }
    }

    private fun sendBars(bars: FloatArray) {
        if (!pageReady || bars.isEmpty()) return
        val text = StringBuilder(bars.size * 3 + 2).append('[')
        for (i in bars.indices) {
            if (i > 0) text.append(',')
            text.append((bars[i].coerceIn(0f, 1f) * 100f).toInt())
        }
        text.append(']')
        call("DAPB.bars", text.toString())
    }

    private fun call(function: String, argument: String) {
        // JSON is valid JavaScript except for these two characters inside strings.
        val safe = argument.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        web.evaluateJavascript("window.DAPB && $function($safe)", null)
    }

    private fun coverUrl(art: Bitmap?, coverRes: Int): String? {
        val bitmap = art ?: coverRes.takeIf { it != 0 }?.let { res ->
            runCatching {
                val drawable = getDrawable(res) ?: return@runCatching null
                Bitmap.createBitmap(COVER_SIZE, COVER_SIZE, Bitmap.Config.ARGB_8888).also {
                    val canvas = Canvas(it)
                    drawable.setBounds(0, 0, COVER_SIZE, COVER_SIZE)
                    drawable.draw(canvas)
                }
            }.getOrNull()
        } ?: return null
        return runCatching {
            val small = CoverTrim.square(bitmap, COVER_SIZE)   // plain borders cut: a round cover has no empty space
            val bytes = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 88, bytes)
            "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun volumePercent(): Int {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
    }

    private fun batteryPercent(): Int? {
        val battery = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (level in 0..100) level else null
    }

    // ---------------------------------------------------------------- permissions and files

    /** The live spectrum needs the microphone permission; the library needs audio access. */
    private fun askPermissionsOnce() {
        if (askedPermissions) return
        askedPermissions = true
        val wanted = listOf(Manifest.permission.RECORD_AUDIO, HubController.library.permission)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), REQUEST_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        HubController.refresh()
    }

    @Deprecated("Framework Activity results; this app has no AndroidX activity dependency.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FILE) return
        val callback = fileCallback ?: return
        fileCallback = null
        val clip = data?.clipData
        val uris: Array<Uri>? = when {
            resultCode != RESULT_OK -> null
            clip != null && clip.itemCount > 0 -> Array(clip.itemCount) { clip.getItemAt(it).uri }
            else -> WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        }
        callback.onReceiveValue(uris)
    }

    // ---------------------------------------------------------------- back

    private fun registerBackHandling() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback { handleBack() }
            backCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        }
    }

    @Deprecated("Used on Android 12 and older; newer versions use OnBackInvokedCallback.")
    override fun onBackPressed() {
        handleBack()
    }

    /** The back gesture works like the device's Back key; on the home menu it leaves the app. */
    private fun handleBack() {
        if (!pageReady) {
            moveTaskToBack(true)
            return
        }
        web.evaluateJavascript(
            "(function(){ if (window.DAPB && DAPB.ui && DAPB.ui.closeExtras()) return 'ok'; return window.DAPB ? DAPB.back() : 'exit'; })()",
        ) { result ->
            if (result?.contains("exit") == true) moveTaskToBack(true)
        }
    }

    // ---------------------------------------------------------------- window

    @Suppress("DEPRECATION") // the pre-Android 11 way to draw behind the system bars
    private fun drawEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    @Suppress("DEPRECATION")
    private fun systemBarInsets(insets: WindowInsets): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            bars.top to bars.bottom
        } else {
            insets.systemWindowInsetTop to insets.systemWindowInsetBottom
        }

    companion object {
        private const val PAGE = "file:///android_asset/dap/index.html"
        private const val BACKGROUND = 0xFF07080C.toInt()
        private const val COVER_SIZE = 160
        private const val LIST_COVER = 96
        private const val REQUEST_PERMISSIONS = 61
        private const val REQUEST_FILE = 62
        private const val PREFS = "dap_view"
        private const val KEY_OFFLINE = "offline"
        private const val SONG_HOST = "dap.local"
        private const val ART_WAIT_MS = 400L
    }
}
