package com.sen0413.ultimatewidget.dap

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.sen0413.ultimatewidget.data.Playlist
import com.sen0413.ultimatewidget.data.PlaylistEntry
import com.sen0413.ultimatewidget.hub.HubController
import com.sen0413.ultimatewidget.hub.PlaylistImporter
import com.sen0413.ultimatewidget.hub.YouTubeLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Runs the whole "send my playlists to the DAP" job:
 *  1. find the exact YouTube video of every song ([DapResolver]),
 *  2. download it as MP3 ([Mp3Fetcher]) and check its length,
 *  3. serve the finished files to the player ([DapServer]),
 *  4. over Bluetooth, hand the player our Wi-Fi and tell it where to download from ([DapBle]).
 * The player then copies the files to its SD card and plays them offline.
 */
object DapHub {
    enum class Phase { WAITING, MATCHING, CHECKED, DOWNLOADING, READY, FAILED }

    data class SongState(
        val key: String,
        val title: String,
        val artist: String,
        val phase: Phase,
        val detail: String = "",
        val percent: Int = 0,
        /** Length the playlist gives for the song, 0 when unknown. */
        val durationSec: Int = 0,
        /** The YouTube video chosen for this song ("" until matched) and how it is described. */
        val videoId: String = "",
        val match: String = "",
        /** The user confirmed or picked this video, so it is never searched again or length-checked. */
        val manual: Boolean = false,
        /** The video's length could not be compared with the song's before downloading. */
        val unchecked: Boolean = false,
        /** Titles were in different scripts, so the match rests on artist and length. */
        val review: Boolean = false,
        /** Clearly the right video; does not need a look. */
        val sure: Boolean = false,
        val doubt: String = "",
    ) {
        /** Worth a human look: no match, or a match that is not clearly right. */
        val needsCheck: Boolean
            get() = phase == Phase.FAILED || (videoId.isNotEmpty() && !manual && !sure)
    }

    data class Ui(
        val running: Boolean = false,
        val message: String = "",
        val songs: List<SongState> = emptyList(),
        val device: DapStatus? = null,
        val deviceLinked: Boolean = false,
        val server: String = "",
        val busy: Boolean = false,
    ) {
        val ready: Int get() = songs.count { it.phase == Phase.READY }
        val failed: Int get() = songs.count { it.phase == Phase.FAILED }
        val toCheck: Int get() = songs.count { it.needsCheck }
    }

    private const val DEVICE_WAIT_MS = 3 * 60 * 60_000L
    private const val IDLE_LINGER_MS = 3 * 60_000L
    private const val ERROR_PATIENCE_MS = 12 * 60_000L

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var app: Context
    private var job: Job? = null
    private var statusJob: Job? = null
    private var server: DapServer? = null
    private var link: DapBle.Link? = null

    private val ready = ConcurrentHashMap<String, Ready>()
    private val readyIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val active: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var manifestText: String? = null
    /** The playlists in the order the manifest lists them (for their covers). */
    @Volatile private var manifestPlaylists: List<Playlist> = emptyList()

    private class Ready(val videoId: String, val size: Long, val durationSec: Int)

    private val provider = object : DapServer.Provider {
        override fun manifest(): String? = manifestText
        override fun file(videoId: String): File? =
            if (videoId in readyIds) Mp3Fetcher.fileFor(app, videoId) else null
        override fun cover(videoId: String): File? =
            if (videoId in readyIds) DapCover.ensure(app, videoId) else null
        override fun playlistCover(index: Int): ByteArray? =
            manifestPlaylists.getOrNull(index)?.let { DapCover.playlist(app, it) }
        override fun statusLine(): String = "DAP phone server: ${readyIds.size} songs ready"
    }

    // ------------------------------------------------------------------ public API

    fun isRunning(): Boolean = job?.isActive == true

    /** Prepares the chosen playlists and sends them to the paired player. */
    fun startSync(context: Context, refreshPlaylists: Boolean) {
        app = context.applicationContext
        if (isRunning()) return
        job = scope.launch {
            try {
                runSync(refreshPlaylists)
            } catch (e: CancellationException) {
                say("Stopped.")
                throw e
            } catch (t: Throwable) {
                say("Sync failed: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                finish()
            }
        }
    }

    fun stop(context: Context) {
        app = context.applicationContext
        active.toList().forEach { Mp3Fetcher.cancel(it) }
        job?.cancel()
    }

    /** Looks for players that are advertising over Bluetooth. */
    suspend fun scan(context: Context): List<DapBle.Found> {
        app = context.applicationContext
        val ble = DapBle(app)
        if (!ble.isAvailable() || !ble.isEnabled()) {
            say("Turn Bluetooth on first.")
            return emptyList()
        }
        _ui.update { it.copy(busy = true, message = "Looking for a DAP…") }
        val found = ble.scan()
        _ui.update { it.copy(busy = false, message = if (found.isEmpty()) "No DAP found. Is it switched on and in range?" else "") }
        return found
    }

    /** Pairs with [found]; true when the player accepted this phone. */
    suspend fun pair(context: Context, found: DapBle.Found): Boolean {
        app = context.applicationContext
        _ui.update { it.copy(busy = true, message = "Pairing with ${found.name}…") }
        val l = DapBle(app).connect(found.address)
        if (l == null) {
            _ui.update { it.copy(busy = false, message = "Could not connect to ${found.name}.") }
            return false
        }
        val token = DapPrefs.phoneToken(app)
        val ok = l.authenticate(token)
        l.close()
        if (ok) DapPrefs.setDevice(app, DapPrefs.PairedDevice(found.name, found.address, token))
        _ui.update {
            it.copy(
                busy = false,
                message = if (ok) "Paired with ${found.name}." else "${found.name} refused. Hold Play for 3 seconds on the player, then pair again.",
            )
        }
        return ok
    }

    /** Forgets the player here and, if it can be reached, on the player too. */
    suspend fun forgetDevice(context: Context) {
        app = context.applicationContext
        val dev = DapPrefs.device(app) ?: return
        _ui.update { it.copy(busy = true, message = "Forgetting ${dev.name}…") }
        runCatching {
            val l = DapBle(app).connect(dev.address)
            if (l != null) {
                if (l.authenticate(dev.token)) l.sendCommand(DapProtocol.UNPAIR_JSON)
                l.close()
            }
        }
        DapPrefs.setDevice(app, null)
        _ui.update { it.copy(busy = false, message = "Device forgotten.", device = null) }
    }

    /** The user chose [link] (a YouTube link or id) for the song [key]. Returns false when it holds no video id. */
    fun setManualVideo(context: Context, key: String, link: String): Boolean {
        val id = DapMatch.videoIdFrom(link) ?: return false
        useVideo(context, key, id, null)
        // A pasted link has no title yet: ask YouTube for it so the list can show what was chosen.
        scope.launch {
            val label = YtSearch.titleOf(id) ?: return@launch
            if (DapPrefs.override(context, key) != id) return@launch
            DapPrefs.setLabel(context, id, label)
            _ui.update { ui -> ui.copy(songs = ui.songs.map { if (it.key == key && it.videoId == id) it.copy(match = label) else it }) }
        }
        return true
    }

    /** Stores the hand-picked video and shows it in the list right away. */
    fun useVideo(context: Context, key: String, videoId: String, label: String?) {
        DapPrefs.setOverride(context, key, videoId)
        if (label != null) DapPrefs.setLabel(context, videoId, label)
        val shown = label ?: DapPrefs.label(context, videoId) ?: DapSource.pageUrl(videoId)
        _ui.update { ui ->
            ui.copy(songs = ui.songs.map {
                if (it.key != key) it
                else it.copy(
                    videoId = videoId, match = shown, manual = true, unchecked = false, review = false, sure = true,
                    phase = if (it.phase == Phase.READY && it.videoId == videoId) Phase.READY else Phase.CHECKED,
                    detail = "chosen by hand",
                )
            })
        }
    }

    /** "This is the right video": the song keeps it, never searched again and not length-checked. */
    fun confirmMatch(context: Context, key: String) {
        val song = _ui.value.songs.firstOrNull { it.key == key } ?: return
        if (song.videoId.isEmpty()) return
        DapPrefs.setOverride(context, key, song.videoId)
        _ui.update { ui -> ui.copy(songs = ui.songs.map { if (it.key == key) it.copy(manual = true, unchecked = false, review = false, sure = true) else it }) }
    }

    suspend fun updateDownloader(context: Context) {
        app = context.applicationContext
        _ui.update { it.copy(busy = true, message = "Updating the downloader…") }
        val result = Mp3Fetcher.updateDownloader(app)
        _ui.update { it.copy(busy = false, message = "Downloader: $result") }
    }

    // ------------------------------------------------------------------ the job

    @Volatile private var quiet = false

    /** Results seen while checking, per song, so the pick list opens at once. */
    private val alternatives = ConcurrentHashMap<String, List<DapMatch.Candidate>>()

    fun alternativesFor(key: String): List<DapMatch.Candidate>? = alternatives[key]

    /**
     * Deletes every downloaded song and forgets every match and hand-picked choice. The player drops
     * its copies at the next successful send, because they are no longer in the list.
     */
    fun clearLibrary(context: Context): Int {
        if (isRunning()) return -1
        val dir = Mp3Fetcher.libraryDir(context)
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".mp3") && f.delete()) removed++
            if (f.isFile && f.name.endsWith(".cov")) f.delete()
            if (f.isFile && f.name.endsWith(".jpg")) f.delete()
        }
        File(dir, "tmp").deleteRecursively()
        DapPrefs.clearSongChoices(context)
        ready.clear()
        readyIds.clear()
        alternatives.clear()
        _ui.update { it.copy(songs = emptyList(), message = "Deleted $removed downloaded songs and all choices.") }
        return removed
    }

    /** Only finds the video for every song, without downloading, so the matches can be checked first. */
    /** True while the song list shows the stored choices ([showSaved]) and not the result of a check or a send. */
    @Volatile private var savedList = false

    /**
     * Fills the song list with what was chosen and downloaded earlier, without searching or using the
     * network, so a song can be found and its video changed right away. Does nothing once a check or send ran.
     */
    fun showSaved(context: Context, playlists: List<Playlist>) {
        app = context.applicationContext
        if (isRunning() || (_ui.value.songs.isNotEmpty() && !savedList)) return
        scope.launch {
            val selected = DapPrefs.selected(app)
            val entries = LinkedHashMap<String, PlaylistEntry>()
            for (pl in playlists) if (pl.id in selected) for (e in pl.entries) entries.putIfAbsent(DapResolver.keyOf(e), e)
            val songs = entries.filterValues { !it.isLocal }.map { (k, e) ->
                val manual = DapPrefs.override(app, k)
                val id = manual ?: DapPrefs.resolved(app, k) ?: e.mediaId?.takeIf(YouTubeLink::isVideoId) ?: ""
                val have = id.isNotEmpty() && DapSource.isValid(id) && Mp3Fetcher.fileFor(app, id).length() >= 10_000
                SongState(
                    k, e.title, e.artist,
                    phase = if (have) Phase.READY else if (id.isNotEmpty()) Phase.CHECKED else Phase.WAITING,
                    durationSec = DapMatch.toSeconds(e.durationMs), videoId = id,
                    match = if (id.isEmpty()) "" else DapPrefs.label(app, id) ?: DapSource.pageUrl(id),
                    manual = manual != null, sure = id == e.mediaId || DapPrefs.sure(app, k),
                )
            }
            _ui.update { ui ->
                if (isRunning() || (ui.songs.isNotEmpty() && !savedList)) ui
                else { savedList = true; ui.copy(songs = songs) }
            }
        }
    }

    fun preview(context: Context, refreshPlaylists: Boolean) {
        app = context.applicationContext
        if (isRunning()) return
        job = scope.launch {
            quiet = true
            try {
                runPreview(refreshPlaylists)
            } catch (e: CancellationException) {
                say("Stopped.")
                throw e
            } catch (t: Throwable) {
                say("Checking failed: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                quiet = false
                _ui.update { it.copy(running = false) }
            }
        }
    }

    private suspend fun runPreview(refresh: Boolean) {
        _ui.update { it.copy(running = true, message = "Finding the video for every song…", songs = emptyList(), server = "") }
        val (_, entries) = collectEntries(refresh) ?: return
        coroutineScope {
            val gate = Semaphore(3)
            for ((key, entry) in entries) {
                launch {
                    gate.withPermit {
                        if (entry.isLocal) {
                            fail(key, "a file on this phone; only YouTube songs are sent for now")
                            return@withPermit
                        }
                        setSong(key) { it.copy(phase = Phase.MATCHING, detail = "finding the exact video") }
                        val r = DapResolver.resolve(app, entry, fresh = true)
                        if (r.alternatives.isNotEmpty()) alternatives[key] = r.alternatives
                        val id = r.videoId
                        if (id == null || !DapSource.isValid(id)) {
                            fail(key, r.reason)
                        } else {
                            setSong(key) { it.copy(phase = Phase.CHECKED, videoId = id, match = r.label ?: id, detail = r.reason, manual = r.manual, unchecked = r.lengthUnchecked && !r.manual, review = r.review && !r.manual, sure = r.sure, doubt = r.doubt) }
                        }
                    }
                }
            }
        }
        val ui = _ui.value
        val sure = ui.songs.count { it.sure || it.manual }
        say(
            "Checked ${ui.songs.size} songs: $sure clearly right, ${ui.toCheck} to look at" +
                (if (ui.failed > 0) " (${ui.failed} without a match)." else ".") +
                " Only those need you; then tap Send to the player.",
        )
    }

    /** The songs of the chosen playlists (refreshed first if asked), also put in the list; null when none are chosen. */
    private suspend fun collectEntries(refresh: Boolean): Pair<List<Playlist>, LinkedHashMap<String, PlaylistEntry>>? {
        val store = HubController.playlists
        val selected = DapPrefs.selected(app)
        if (refresh) {
            say("Updating the playlists from Spotify and YouTube Music…")
            for (id in selected) {
                if (PlaylistImporter.sourceOf(app, id) == null) continue
                runCatching { PlaylistImporter.sync(app, store, id) }
            }
        }
        val playlists = store.playlists.value.filter { it.id in selected }
        if (playlists.isEmpty()) {
            say("Choose at least one playlist first.")
            return null
        }
        val entries = LinkedHashMap<String, PlaylistEntry>()
        for (pl in playlists) for (e in pl.entries) entries.putIfAbsent(DapResolver.keyOf(e), e)
        savedList = false
        _ui.update { ui ->
            ui.copy(songs = entries.map { (k, e) -> SongState(k, e.title, e.artist, Phase.WAITING, durationSec = DapMatch.toSeconds(e.durationMs)) })
        }
        return playlists to entries
    }

    private suspend fun runSync(refresh: Boolean) {
        ready.clear()
        readyIds.clear()
        manifestText = null
        _ui.update { it.copy(running = true, message = "Starting…", songs = emptyList(), server = "") }
        DapService.start(app)

        if (DapPrefs.wifiOnly(app) && !onWifi()) {
            say("Wi-Fi only is on, but the phone is not on Wi-Fi.")
            return
        }
        val (playlists, entries) = collectEntries(refresh) ?: return

        val dapServer = DapServer(provider)
        if (!dapServer.start()) {
            say("Could not open a network port on the phone.")
            return
        }
        server = dapServer

        coroutineScope {
            launch { connectDevice() }
            // Each song is downloaded and then converted to MP3 by ffmpeg, which uses one core per song.
            // Two at a time left most of the phone idle; more than four makes YouTube throttle the downloads.
            val gate = Semaphore((Runtime.getRuntime().availableProcessors() / 2 + 1).coerceIn(2, 4))
            for ((key, entry) in entries) {
                launch { gate.withPermit { processSong(key, entry, playlists) } }
            }
        }

        removeUnusedFiles(entries)
        rebuildManifest(playlists)
        val ui = _ui.value
        say("Ready: ${ui.ready} of ${ui.songs.size} songs" + if (ui.failed > 0) ", ${ui.failed} failed." else ".")
        finishDeviceSync()
    }

    private suspend fun processSong(key: String, entry: PlaylistEntry, playlists: List<Playlist>) {
        if (entry.isLocal) {
            fail(key, "a file on this phone; only YouTube songs are sent for now")
            return
        }
        setSong(key) { it.copy(phase = Phase.MATCHING, detail = "finding the exact video") }
        val resolution = DapResolver.resolve(app, entry)
        val id = resolution.videoId
        if (id == null || !DapSource.isValid(id)) {
            fail(key, resolution.reason)
            return
        }
        setSong(key) { it.copy(videoId = id, match = resolution.label ?: id, manual = resolution.manual, review = resolution.review && !resolution.manual, sure = resolution.sure) }
        val file = Mp3Fetcher.fileFor(app, id)
        if (!file.exists() || file.length() < 10_000) {
            setSong(key) { it.copy(phase = Phase.DOWNLOADING, detail = "downloading", percent = 0) }
            active += id
            val error = try {
                Mp3Fetcher.download(app, id) { p -> setSong(key) { s -> s.copy(percent = p) } }
            } finally {
                active -= id
            }
            if (error != null) {
                fail(key, error)
                return
            }
        }
        val actual = Mp3Fetcher.durationSec(file)
        val wanted = DapMatch.toSeconds(entry.durationMs)
        if (!resolution.manual && wanted > 0 && actual > 0 && (actual - wanted > DapMatch.VIDEO_LONGER_SEC || wanted - actual > DapMatch.SONG_SHORTER_SEC)) {
            file.delete()
            DapPrefs.setResolved(app, key, null)
            fail(key, "the download is $actual s long but the song is $wanted s, so it is another version")
            return
        }
        ready[key] = Ready(id, file.length(), if (actual > 0) actual else wanted)
        readyIds += id
        setSong(key) { it.copy(phase = Phase.READY, detail = resolution.reason, percent = 100) }
    }

    private fun fail(key: String, reason: String) {
        setSong(key) { it.copy(phase = Phase.FAILED, detail = reason) }
    }

    private fun setSong(key: String, change: (SongState) -> SongState) {
        _ui.update { ui -> ui.copy(songs = ui.songs.map { if (it.key == key) change(it) else it }) }
        if (quiet) return
        val ui = _ui.value
        DapService.update(app, "Ready ${ui.ready} of ${ui.songs.size}" + if (ui.failed > 0) " · ${ui.failed} failed" else "")
    }

    private fun say(text: String) {
        _ui.update { it.copy(message = text) }
    }

    /** Builds the list the player reads. Only complete files are listed, and only once everything is processed. */
    private fun rebuildManifest(playlists: List<Playlist>) {
        val takenDirs = HashSet<String>()
        val groups = playlists.map { pl ->
            val dir = DapManifest.uniqueName(DapManifest.safeName(pl.name), "Playlist ${pl.id}", takenDirs)
            val takenFiles = HashSet<String>()
            val seen = HashSet<String>()
            val items = pl.entries.mapNotNull { e ->
                val r = ready[DapResolver.keyOf(e)] ?: return@mapNotNull null
                if (!seen.add(r.videoId)) return@mapNotNull null
                val name = DapManifest.uniqueName(DapManifest.safeName("${e.artist} - ${e.title}"), r.videoId, takenFiles, ".mp3")
                DapManifest.Item(r.videoId, r.size, name, e.artist, e.title, r.durationSec)
            }
            DapManifest.Group(dir, pl.name, items)
        }
        manifestPlaylists = playlists
        manifestText = DapManifest.build(groups)
    }

    /**
     * The chosen playlists and the video confirmed for each song, as JSON for the desktop tool.
     * Null when no playlist is selected. Songs with no video yet are listed under "missing".
     */
    fun exportForPc(context: Context): String? {
        val selected = DapPrefs.selected(context)
        val playlists = HubController.playlists.playlists.value.filter { it.id in selected }
        if (playlists.isEmpty()) return null
        val takenDirs = HashSet<String>()
        val groups = playlists.map { pl ->
            val dir = DapManifest.uniqueName(DapManifest.safeName(pl.name), "Playlist ${pl.id}", takenDirs)
            val takenFiles = HashSet<String>()
            val seen = HashSet<String>()
            val songs = ArrayList<DapExport.Song>()
            val missing = ArrayList<String>()
            for (e in pl.entries) {
                val key = DapResolver.keyOf(e)
                val id = (DapPrefs.override(context, key) ?: DapPrefs.resolved(context, key)
                    ?: e.mediaId?.takeIf(YouTubeLink::isVideoId))?.takeIf { DapSource.isValid(it) }
                if (id == null) {
                    missing += "${e.artist} - ${e.title}"
                    continue
                }
                if (!seen.add(id)) continue
                val file = DapManifest.uniqueName(DapManifest.safeName("${e.artist} - ${e.title}"), id, takenFiles, ".mp3")
                val url = DapPrefs.page(context, id) ?: DapSource.downloadUrl(id)
                songs += DapExport.Song(id, url, file, e.artist, e.title, DapMatch.toSeconds(e.durationMs))
            }
            DapExport.Group(dir, pl.name, songs, missing)
        }
        return DapExport.build(groups)
    }

    /** Deletes downloaded files that no chosen playlist needs any more. */
    private fun removeUnusedFiles(entries: Map<String, PlaylistEntry>) {
        val wanted = HashSet<String>(readyIds)
        for ((key, e) in entries) {
            DapPrefs.override(app, key)?.let { wanted += it }
            DapPrefs.resolved(app, key)?.let { wanted += it }
            e.mediaId?.takeIf(YouTubeLink::isVideoId)?.let { wanted += it }
        }
        Mp3Fetcher.libraryDir(app).listFiles { f -> f.isFile && f.name.endsWith(".mp3") }?.forEach {
            if (it.name.removeSuffix(".mp3") !in wanted) it.delete()
        }
        Mp3Fetcher.libraryDir(app).listFiles { f -> f.isFile && f.name.endsWith(".cov") }?.forEach {
            if (it.name.removeSuffix(".cov") !in wanted) it.delete()
        }
        Mp3Fetcher.libraryDir(app).listFiles { f -> f.isFile && f.name.endsWith(".jpg") }?.forEach {
            if (it.name.removeSuffix(".jpg") !in wanted) it.delete()
        }
    }

    // ------------------------------------------------------------------ the player

    private suspend fun connectDevice() {
        val dev = DapPrefs.device(app)
        if (dev == null) {
            say("No player paired yet: the songs are prepared, but nothing is sent.")
            return
        }
        val ble = DapBle(app)
        if (!ble.isAvailable() || !ble.isEnabled()) {
            say("Bluetooth is off, so the player cannot be reached.")
            return
        }
        say("Connecting to ${dev.name}…")
        val l = ble.connect(dev.address)
        if (l == null) {
            say("Could not reach ${dev.name}. The songs are still prepared.")
            return
        }
        link = l
        statusJob = scope.launch {
            launch { l.status.collect { s -> _ui.update { it.copy(device = s) } } }
            launch { l.connected.collect { c -> _ui.update { it.copy(deviceLinked = c) } } }
        }
        if (!l.authenticate(dev.token)) {
            say("${dev.name} did not accept this phone. Hold Play for 3 seconds on the player and pair again.")
            return
        }
        var known = l.status.value
        if (known == null || known.wifi != "connected" || known.ip.isEmpty()) {
            val ssid = DapPrefs.wifiSsid(app)
            if (ssid.isBlank()) {
                say("Enter the Wi-Fi name and password first.")
                return
            }
            say("Sending the Wi-Fi to ${dev.name}…")
            l.sendWifi(ssid, DapPrefs.wifiPass(app))
            known = l.waitFor(35_000) { (it.wifi == "connected" && it.ip.isNotEmpty()) || it.wifi == "failed" }
            if (known == null || known.wifi != "connected") {
                say("The player could not join \"$ssid\". It supports 2.4 GHz networks only; check the password.")
                return
            }
        }
        val state: DapStatus = known ?: return
        val ip = DapProtocol.pickLocalIp(state.ip, localAddresses())
        val port = server?.port ?: 0
        if (ip == null || port == 0) {
            say("The phone has no address on the player's network.")
            return
        }
        _ui.update { it.copy(server = "$ip:$port") }
        say("${dev.name} is on Wi-Fi. Preparing the songs…")
    }

    /** All songs are processed: tell the player to download, then keep serving until it is done. */
    /** Opens a fresh Bluetooth link to the paired player and makes it the current one; null when that fails. */
    private suspend fun reconnectDevice(): DapBle.Link? {
        val dev = DapPrefs.device(app) ?: return null
        val fresh = DapBle(app).connect(dev.address)
        if (fresh == null || !fresh.authenticate(dev.token)) {
            fresh?.close()
            return null
        }
        link?.close()
        link = fresh
        statusJob?.cancel()
        statusJob = scope.launch {
            launch { fresh.status.collect { s -> _ui.update { it.copy(device = s) } } }
            launch { fresh.connected.collect { c -> _ui.update { it.copy(deviceLinked = c) } } }
        }
        return fresh
    }

    private suspend fun finishDeviceSync() {
        val address = _ui.value.server
        var l = link
        // The link was opened before the songs were prepared, which can take hours: it may have dropped since.
        if (address.isNotEmpty() && DapPrefs.device(app) != null && (l == null || !l.connected.value)) {
            say("Reconnecting to the player…")
            for (attempt in 1..3) {
                l = reconnectDevice()
                if (l != null) break
                delay(5_000L * attempt)
            }
        }
        if (l == null || !l.connected.value || address.isEmpty()) {
            say(_ui.value.message + " Nothing was sent to a player.")
            return
        }
        say("Sending to the player…")
        l.sendCommand(DapProtocol.syncJson(address))
        l.waitFor(20_000) { it.sync == "running" }
        // Wait for the player to finish. If Bluetooth drops meanwhile (the player keeps going by itself),
        // reconnect and ask it again, so progress and the final result are still seen.
        var current: DapBle.Link = l
        val deadline = System.currentTimeMillis() + DEVICE_WAIT_MS
        var done: DapStatus? = null
        var gaveUp = false
        var errorSince = 0L
        while (done == null && System.currentTimeMillis() < deadline) {
            done = current.waitFor(30_000) { it.sync == "done" }
            if (done != null) break
            // The player retries by itself (15 s to 5 min apart) when a copy fails, so keep serving a while.
            if (current.status.value?.sync == "error") {
                if (errorSince == 0L) errorSince = System.currentTimeMillis()
                if (System.currentTimeMillis() - errorSince > ERROR_PATIENCE_MS) { gaveUp = true; break }
            } else {
                errorSince = 0L
            }
            if (current.connected.value) continue
            say("Bluetooth dropped, reconnecting to the player…")
            val fresh = reconnectDevice()
            if (fresh == null) {
                delay(10_000)
                continue
            }
            current = fresh
            if (fresh.status.value?.sync != "running") {
                fresh.sendCommand(DapProtocol.syncJson(address))
                fresh.waitFor(20_000) { it.sync == "running" }
            }
            say("Reconnected. Waiting for the player…")
        }
        say(
            when {
                done != null -> "Done. The player has ${done.tracks} songs."
                gaveUp -> "The player could not copy everything. Run Send to the player again."
                else -> "The player did not finish in time. It will keep trying while this phone serves."
            },
        )
        // Let a slow player finish its last request before the server goes away.
        val s = server
        val until = System.currentTimeMillis() + 5_000
        while (s != null && System.currentTimeMillis() - s.lastRequestAt < 5_000 && System.currentTimeMillis() < until + IDLE_LINGER_MS) {
            delay(1_000)
        }
    }

    private fun finish() {
        statusJob?.cancel()
        statusJob = null
        link?.close()
        link = null
        server?.stop()
        server = null
        manifestText = null
        _ui.update { it.copy(running = false, deviceLinked = false) }
        DapService.stop(app)
    }

    // ------------------------------------------------------------------ helpers

    private fun onWifi(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun localAddresses(): List<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
}
