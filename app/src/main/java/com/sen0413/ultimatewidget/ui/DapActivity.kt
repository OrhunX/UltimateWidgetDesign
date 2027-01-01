package com.sen0413.ultimatewidget.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.sen0413.ultimatewidget.R
import com.sen0413.ultimatewidget.dap.DapBle
import com.sen0413.ultimatewidget.dap.DapHub
import com.sen0413.ultimatewidget.dap.DapProtocol
import com.sen0413.ultimatewidget.dap.DapMatch
import com.sen0413.ultimatewidget.dap.DapPrefs
import com.sen0413.ultimatewidget.dap.DapResolver
import com.sen0413.ultimatewidget.dap.DapSource
import com.sen0413.ultimatewidget.dap.ExtraSearch
import com.sen0413.ultimatewidget.dap.Mp3Fetcher
import com.sen0413.ultimatewidget.dap.YtSearch
import com.sen0413.ultimatewidget.data.Playlist
import com.sen0413.ultimatewidget.hub.HubController
import com.sen0413.ultimatewidget.ui.kit.ProgressStrip
import com.sen0413.ultimatewidget.ui.kit.Appearance
import com.sen0413.ultimatewidget.ui.kit.Ink
import com.sen0413.ultimatewidget.ui.kit.TextRole
import com.sen0413.ultimatewidget.ui.kit.Type
import com.sen0413.ultimatewidget.ui.kit.add
import com.sen0413.ultimatewidget.ui.kit.card
import com.sen0413.ultimatewidget.ui.kit.chip
import com.sen0413.ultimatewidget.ui.kit.column
import com.sen0413.ultimatewidget.ui.kit.dp
import com.sen0413.ultimatewidget.ui.kit.iconButton
import com.sen0413.ultimatewidget.ui.kit.label
import com.sen0413.ultimatewidget.ui.kit.pill
import com.sen0413.ultimatewidget.ui.kit.rounded
import com.sen0413.ultimatewidget.ui.kit.row
import com.sen0413.ultimatewidget.ui.kit.setChipSelected
import com.sen0413.ultimatewidget.ui.views.AmbientBackgroundView
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The DAP screen: pair the player over Bluetooth, give it the Wi-Fi, choose which playlists it
 * should get, and watch the songs being matched, downloaded and sent.
 */
class DapActivity : Activity() {
    private lateinit var deviceLine: TextView
    private lateinit var messageLine: TextView
    private lateinit var summaryLine: TextView
    private lateinit var prepText: TextView
    private lateinit var prepBar: ProgressStrip
    private lateinit var playerText: TextView
    private lateinit var playerBar: ProgressStrip
    private lateinit var sendButton: TextView
    private lateinit var checkButton: TextView
    private lateinit var fixButton: TextView
    private lateinit var stopButton: TextView
    private lateinit var ssidInput: EditText
    private lateinit var passInput: EditText
    private lateinit var searchInput: EditText
    private lateinit var playlistsBox: LinearLayout
    private lateinit var songsBox: LinearLayout

    private val jobs = ArrayList<Job>()
    private val handler = Handler(Looper.getMainLooper())
    private var renderQueued = false
    private var refreshFirst = true
    private var pendingAfterPermission: (() -> Unit)? = null
    private var shownSongs: List<DapHub.SongState>? = null

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        Appearance.load(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }

        deviceLine = label("", TextRole.BODY, Ink.MIST)
        messageLine = label("", TextRole.BODY, Ink.LAVENDER)
        summaryLine = label("", TextRole.LABEL, Ink.PAPER)
        prepText = label("", TextRole.CAPTION, Ink.MIST)
        prepBar = ProgressStrip(this)
        playerText = label("", TextRole.CAPTION, Ink.MIST)
        playerBar = ProgressStrip(this)
        ssidInput = input(getString(R.string.dap_wifi_ssid_hint), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        passInput = input(getString(R.string.dap_wifi_pass_hint), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        ssidInput.setText(DapPrefs.wifiSsid(this))
        passInput.setText(DapPrefs.wifiPass(this))
        playlistsBox = column {}
        songsBox = column {}
        searchInput = input(getString(R.string.dap_search_hint), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    handler.removeCallbacks(searchNow)
                    handler.postDelayed(searchNow, 200)
                }
            })
        }
        sendButton = pill(getString(R.string.dap_send), filled = true) { send() }
        checkButton = pill(getString(R.string.dap_check), filled = false) { check() }
        fixButton = pill(getString(R.string.dap_fix_failed, 0), filled = false) { fixFailed() }
        stopButton = pill(getString(R.string.dap_stop), filled = false) { DapHub.stop(this) }

        val content = column {
            setPadding(dp(24), dp(12), dp(24), dp(32))
            add(row {
                add(iconButton(R.drawable.ic_back, getString(R.string.dap_back)) { finish() }, ViewGroup.LayoutParams.WRAP_CONTENT)
                add(label(getString(R.string.dap_title), TextRole.DISPLAY), ViewGroup.LayoutParams.WRAP_CONTENT, start = dp(8))
            })
            add(label(getString(R.string.dap_subtitle), TextRole.BODY, Ink.MIST), top = dp(4))

            add(card {
                add(label(getString(R.string.dap_device_title), TextRole.HEADING))
                add(deviceLine, top = dp(6))
                add(row {
                    add(pill(getString(R.string.dap_find), filled = true) { findAndPair() }, ViewGroup.LayoutParams.WRAP_CONTENT)
                    add(pill(getString(R.string.dap_forget), filled = false) { forget() }, ViewGroup.LayoutParams.WRAP_CONTENT, start = dp(8))
                }, top = dp(12))
            }, top = dp(16))

            add(card {
                add(label(getString(R.string.dap_wifi_title), TextRole.HEADING))
                add(label(getString(R.string.dap_wifi_body), TextRole.CAPTION, Ink.MIST), top = dp(4))
                add(ssidInput, top = dp(12))
                add(passInput, top = dp(8))
                add(pill(getString(R.string.dap_wifi_save), filled = false) { saveWifi(true) }, ViewGroup.LayoutParams.WRAP_CONTENT, top = dp(12))
            }, top = dp(16))

            add(card {
                add(label(getString(R.string.dap_playlists_title), TextRole.HEADING))
                add(label(getString(R.string.dap_playlists_body), TextRole.CAPTION, Ink.MIST), top = dp(4))
                add(playlistsBox, top = dp(8))
            }, top = dp(16))

            add(card {
                add(label(getString(R.string.dap_options_title), TextRole.HEADING))
                add(optionRow(getString(R.string.dap_update_first), refreshFirst) { refreshFirst = it }, top = dp(8))
                add(optionRow(getString(R.string.dap_normalize), DapPrefs.normalize(this@DapActivity)) { DapPrefs.setNormalize(this@DapActivity, it) }, top = dp(8))
                add(pill(getString(R.string.dap_clear), filled = false) { confirmClear() }, ViewGroup.LayoutParams.WRAP_CONTENT, top = dp(12))
                add(optionRow(getString(R.string.dap_src_niconico), DapPrefs.niconico(this@DapActivity)) { DapPrefs.setNiconico(this@DapActivity, it) }, top = dp(8))
                add(optionRow(getString(R.string.dap_src_soundcloud), DapPrefs.soundcloud(this@DapActivity)) { DapPrefs.setSoundcloud(this@DapActivity, it) }, top = dp(8))
                add(optionRow(getString(R.string.dap_wifi_only), DapPrefs.wifiOnly(this@DapActivity)) { DapPrefs.setWifiOnly(this@DapActivity, it) }, top = dp(8))
                add(pill(getString(R.string.dap_export_pc), filled = false) { exportForPc() }, ViewGroup.LayoutParams.WRAP_CONTENT, top = dp(12))
                add(pill(getString(R.string.dap_update_downloader), filled = false) {
                    HubController.scope.launch { DapHub.updateDownloader(this@DapActivity) }
                }, ViewGroup.LayoutParams.WRAP_CONTENT, top = dp(12))
            }, top = dp(16))

            add(card {
                add(messageLine)
                add(summaryLine, top = dp(6))
                add(prepText, top = dp(10))
                add(prepBar, height = dp(8), top = dp(4))
                add(playerText, top = dp(10))
                add(playerBar, height = dp(8), top = dp(4))
                add(row {
                    add(sendButton, ViewGroup.LayoutParams.WRAP_CONTENT)
                    add(stopButton, ViewGroup.LayoutParams.WRAP_CONTENT, start = dp(8))
                }, top = dp(12))
                add(row {
                    add(checkButton, ViewGroup.LayoutParams.WRAP_CONTENT)
                    add(fixButton, ViewGroup.LayoutParams.WRAP_CONTENT, start = dp(8))
                }, top = dp(8))
            }, top = dp(16))

            add(card {
                add(label(getString(R.string.dap_songs_title), TextRole.HEADING))
                add(optionRow(getString(R.string.dap_only_to_check), onlyToCheck) {
                    onlyToCheck = it
                    showSongs(DapHub.ui.value.songs)
                }, top = dp(8))
                add(searchInput, top = dp(8))
                add(songsBox, top = dp(8))
            }, top = dp(16))
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(content)
        }
        val root = FrameLayout(this).apply {
            val match = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(AmbientBackgroundView(this@DapActivity), match)
            addView(scroll, match)
            setOnApplyWindowInsetsListener { _, insets ->
                val (top, bottom) = barInsets(insets)
                scroll.setPadding(0, top, 0, bottom)
                insets
            }
        }
        setContentView(root)

        jobs += HubController.scope.launch { DapHub.ui.collect { queueRender() } }
        jobs += HubController.scope.launch { HubController.playlists.playlists.collect { showPlaylists(it); DapHub.showSaved(this@DapActivity, it) } }
        render()
    }

    override fun onDestroy() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- building blocks

    private fun input(hintText: String, type: Int): EditText = EditText(this).apply {
        hint = hintText
        inputType = type
        maxLines = 1
        setTextColor(Ink.PAPER)
        setHintTextColor(Ink.FAINT)
        typeface = Type.text(context)
        textSize = 15f
        background = rounded(Ink.SURFACE, dp(14f), Ink.STROKE, dp(1))
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun optionRow(text: String, initial: Boolean, onChange: (Boolean) -> Unit): View = row {
        val on = chip(getString(R.string.on)) {}
        val off = chip(getString(R.string.off)) {}
        fun sync(value: Boolean) {
            on.setChipSelected(value)
            off.setChipSelected(!value)
        }
        on.setOnClickListener { sync(true); onChange(true) }
        off.setOnClickListener { sync(false); onChange(false) }
        sync(initial)
        add(label(text, TextRole.BODY), 0, weight = 1f)
        add(on, ViewGroup.LayoutParams.WRAP_CONTENT, dp(40), start = dp(8))
        add(off, ViewGroup.LayoutParams.WRAP_CONTENT, dp(40), start = dp(8))
    }

    @Suppress("DEPRECATION")
    private fun barInsets(insets: WindowInsets): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            bars.top to maxOf(bars.bottom, ime.bottom)
        } else {
            insets.systemWindowInsetTop to insets.systemWindowInsetBottom
        }

    // ---------------------------------------------------------------- state

    private fun queueRender() {
        if (renderQueued) return
        renderQueued = true
        handler.postDelayed({
            renderQueued = false
            render()
        }, 250)
    }

    private fun render() {
        val ui = DapHub.ui.value
        val dev = DapPrefs.device(this)
        deviceLine.text = when {
            dev == null -> getString(R.string.dap_device_none)
            ui.device != null && ui.deviceLinked -> getString(
                R.string.dap_device_linked, dev.name, ui.device.wifi, ui.device.tracks, ui.device.freeMb,
            )
            else -> getString(R.string.dap_device_paired, dev.name)
        }
        messageLine.text = ui.message
        messageLine.visibility = if (ui.message.isEmpty()) View.GONE else View.VISIBLE
        summaryLine.text = if (ui.songs.isEmpty()) "" else
            getString(R.string.dap_summary, ui.ready, ui.songs.size, ui.failed) + " · " + getString(R.string.dap_to_check_count, ui.toCheck)
        summaryLine.visibility = if (ui.songs.isEmpty()) View.GONE else View.VISIBLE
        // Progress bars: songs prepared on the phone, and songs copied to the player.
        val prepDone = ui.ready + ui.failed
        val showPrep = ui.running && ui.songs.isNotEmpty()
        prepText.text = getString(R.string.dap_progress_prepared, prepDone, ui.songs.size, DapProtocol.percent(prepDone, ui.songs.size))
        prepBar.fraction = if (ui.songs.isEmpty()) 0f else prepDone.toFloat() / ui.songs.size
        for (v in listOf(prepText, prepBar)) v.visibility = if (showPrep) View.VISIBLE else View.GONE
        val st = ui.device
        val showPlayer = st != null && ui.deviceLinked && st.total > 0 && (st.sync == "running" || st.sync == "error")
        if (st != null) {
            playerText.text = getString(R.string.dap_progress_player, st.done, st.total, DapProtocol.percent(st.done, st.total))
            playerBar.fraction = if (st.total > 0) st.done.toFloat() / st.total else 0f
        }
        for (v in listOf(playerText, playerBar)) v.visibility = if (showPlayer) View.VISIBLE else View.GONE
        val locked = ui.running || ui.busy
        sendButton.alpha = if (locked) 0.4f else 1f
        sendButton.isEnabled = !locked
        checkButton.alpha = if (locked) 0.4f else 1f
        checkButton.isEnabled = !locked
        stopButton.visibility = if (ui.running) View.VISIBLE else View.GONE
        checkButton.visibility = if (ui.running) View.GONE else View.VISIBLE
        fixButton.visibility = if (!ui.running && (ui.toCheck > 0 || picking)) View.VISIBLE else View.GONE
        fixButton.text = getString(R.string.dap_fix_failed, ui.toCheck)
        if (ui.songs != shownSongs || ui.running != shownRunning) {
            shownSongs = ui.songs
            shownRunning = ui.running
            showSongs(ui.songs)
        }
    }

    private fun showPlaylists(all: List<Playlist>) {
        playlistsBox.removeAllViews()
        if (all.isEmpty()) {
            playlistsBox.add(label(getString(R.string.dap_playlists_none), TextRole.CAPTION, Ink.MIST))
            return
        }
        val selected = DapPrefs.selected(this).toMutableSet()
        for (pl in all) {
            val c = chip("${pl.name} · ${pl.entries.size}") {}
            c.setChipSelected(pl.id in selected)
            c.setOnClickListener {
                if (!selected.add(pl.id)) selected.remove(pl.id)
                c.setChipSelected(pl.id in selected)
                DapPrefs.setSelected(this, selected)
                DapHub.showSaved(this, HubController.playlists.playlists.value)
            }
            playlistsBox.add(c, ViewGroup.LayoutParams.WRAP_CONTENT, dp(40), top = dp(8))
        }
    }

    private var onlyToCheck = true
    private val searchNow = Runnable { showSongs(DapHub.ui.value.songs) }

    /** Lower case without accents (Turkish letters included), so "sarki" finds "Şarkı". */
    private fun plain(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "").replace('ı', 'i')
    private var shownRunning = false

    private fun showSongs(songs: List<DapHub.SongState>) {
        songsBox.removeAllViews()
        if (songs.isEmpty()) {
            songsBox.add(label(getString(R.string.dap_songs_none), TextRole.CAPTION, Ink.MIST))
            return
        }
        val busy = DapHub.ui.value.running
        // While working, everything is shown; afterwards only the songs that need a look (if chosen).
        // A search looks through every song, by title or artist; each typed word must be found.
        val words = plain(searchInput.text.toString()).split(' ').filter { it.isNotBlank() }
        val visible = when {
            words.isNotEmpty() -> songs.filter { s -> plain("${s.title} ${s.artist}").let { t -> words.all(t::contains) } }
            onlyToCheck && !busy -> songs.filter { it.needsCheck }
            else -> songs
        }
        if (visible.isEmpty() && words.isNotEmpty()) {
            songsBox.add(label(getString(R.string.dap_search_none), TextRole.CAPTION, Ink.MIST))
            return
        }
        if (visible.isEmpty()) {
            songsBox.add(label(getString(R.string.dap_all_sure, songs.size), TextRole.CAPTION, Ink.LAVENDER))
            return
        }
        // Shown views are capped so a 500-song list stays smooth; the rest is counted.
        val cap = 150
        for (s in visible.take(cap)) {
            val color = when (s.phase) {
                DapHub.Phase.READY -> Ink.LAVENDER
                DapHub.Phase.FAILED -> Ink.EMBER
                else -> Ink.MIST
            }
            val status = when (s.phase) {
                DapHub.Phase.WAITING -> getString(R.string.dap_phase_waiting)
                DapHub.Phase.MATCHING -> getString(R.string.dap_phase_matching)
                DapHub.Phase.CHECKED -> getString(R.string.dap_phase_checked)
                DapHub.Phase.DOWNLOADING -> getString(R.string.dap_phase_downloading, s.percent)
                DapHub.Phase.READY -> getString(R.string.dap_phase_ready)
                DapHub.Phase.FAILED -> getString(R.string.dap_phase_failed)
            }
            songsBox.add(column {
                setPadding(0, dp(8), 0, dp(8))
                add(row {
                    add(label("${s.title} · ${s.artist}", TextRole.BODY, maxLines = 1), 0, weight = 1f)
                    add(label(status, TextRole.LABEL, color), ViewGroup.LayoutParams.WRAP_CONTENT, start = dp(8))
                })
                if (s.detail.isNotEmpty() && s.phase != DapHub.Phase.WAITING) {
                    add(label(s.detail, TextRole.CAPTION, color), top = dp(2))
                }
                if (s.videoId.isNotEmpty() && s.phase != DapHub.Phase.FAILED) {
                    add(label(getString(R.string.dap_match_line, s.match), TextRole.CAPTION, Ink.MIST), top = dp(2))
                    add(label(DapSource.pageUrl(s.videoId).removePrefix("https://"), TextRole.CAPTION, Ink.MIST), top = dp(1))
                    if (s.manual) add(label(getString(R.string.dap_confirmed), TextRole.CAPTION, Ink.LAVENDER), top = dp(1))
                    else if (s.doubt.isNotEmpty()) add(label(getString(R.string.dap_doubt, s.doubt), TextRole.CAPTION, Ink.EMBER), top = dp(1))
                    else if (s.review) add(label(getString(R.string.dap_review), TextRole.CAPTION, Ink.EMBER), top = dp(1))
                    else if (s.unchecked) add(label(getString(R.string.dap_unchecked), TextRole.CAPTION, Ink.EMBER), top = dp(1))
                }
                if (s.phase != DapHub.Phase.WAITING && s.phase != DapHub.Phase.MATCHING && s.phase != DapHub.Phase.DOWNLOADING) {
                    add(row {
                        if (s.videoId.isNotEmpty()) {
                            add(pill(getString(R.string.dap_open_video), filled = false) { openVideo(s.videoId) }, ViewGroup.LayoutParams.WRAP_CONTENT)
                            if (!s.manual) {
                                add(pill(getString(R.string.dap_looks_right), filled = false) { DapHub.confirmMatch(this@DapActivity, s.key) }, ViewGroup.LayoutParams.WRAP_CONTENT, start = dp(8))
                            }
                        }
                        add(pill(getString(R.string.dap_change), filled = false) { changeVideo(s) }, ViewGroup.LayoutParams.WRAP_CONTENT, start = if (s.videoId.isNotEmpty()) dp(8) else 0)
                    }, top = dp(6))
                }
            })
        }
        if (visible.size > cap) {
            songsBox.add(label(getString(R.string.dap_more_songs, visible.size - cap), TextRole.CAPTION, Ink.MIST), top = dp(8))
        }
    }

    // ---------------------------------------------------------------- actions

    private fun saveWifi(announce: Boolean) {
        DapPrefs.setWifi(this, ssidInput.text.toString().trim(), passInput.text.toString())
        if (announce) toast(getString(R.string.dap_wifi_saved))
    }

    /** Finds the video for each song without downloading, so the matches can be reviewed first. */
    private fun check() {
        if (DapPrefs.selected(this).isEmpty()) {
            toast(getString(R.string.dap_choose_playlist))
            return
        }
        DapHub.preview(this, refreshFirst)
    }

    private fun send() {
        saveWifi(false)
        if (DapPrefs.selected(this).isEmpty()) {
            toast(getString(R.string.dap_choose_playlist))
            return
        }
        val extra = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        withBluetooth(extra) { DapHub.startSync(this, refreshFirst) }
    }

    private fun findAndPair() {
        withBluetooth {
            HubController.scope.launch {
                val found = DapHub.scan(this@DapActivity)
                when {
                    found.isEmpty() -> Unit
                    found.size == 1 -> pairWith(found[0])
                    else -> chooseDevice(found)
                }
            }
        }
    }

    private fun chooseDevice(found: List<DapBle.Found>) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(R.string.dap_pick_device)
            .setItems(found.map { "${it.name} (${it.address})" }.toTypedArray()) { _, which -> pairWith(found[which]) }
            .show()
    }

    private fun pairWith(found: DapBle.Found) {
        HubController.scope.launch { DapHub.pair(this@DapActivity, found) }
    }

    private fun forget() {
        if (DapPrefs.device(this) == null) return
        withBluetooth { HubController.scope.launch { DapHub.forgetDevice(this@DapActivity) } }
    }

    private fun openVideo(id: String) {
        val url = DapPrefs.page(this, id) ?: DapSource.pageUrl(id)
        runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
    }

    private fun changeVideo(song: DapHub.SongState) {
        val items = arrayOf(getString(R.string.dap_pick_result), getString(R.string.dap_paste_link))
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(getString(R.string.dap_paste_title, song.title))
            .setItems(items) { _, which -> if (which == 0) pickResult(song) else pasteLink(song) }
            .setNegativeButton(R.string.playlist_cancel, null)
            .show()
    }

    /** Lists the closest YouTube results for a failed song so the right one can be chosen with a tap. */
    /** Two confirmations: this deletes every download and every hand-picked choice. */
    private fun confirmClear() {
        if (DapHub.ui.value.running) {
            toast(getString(R.string.dap_clear_busy))
            return
        }
        val count = Mp3Fetcher.libraryDir(this).listFiles()?.count { it.name.endsWith(".mp3") } ?: 0
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(R.string.dap_clear)
            .setMessage(getString(R.string.dap_clear_first, count))
            .setNegativeButton(R.string.playlist_cancel, null)
            .setPositiveButton(R.string.dap_clear_continue) { _, _ ->
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(R.string.dap_clear_sure_title)
                    .setMessage(R.string.dap_clear_second)
                    .setNegativeButton(R.string.playlist_cancel, null)
                    .setPositiveButton(R.string.dap_clear_do) { _, _ ->
                        val n = DapHub.clearLibrary(this)
                        toast(if (n < 0) getString(R.string.dap_clear_busy) else getString(R.string.dap_clear_done, n))
                    }
                    .show()
            }
            .show()
    }

    private var picking = false
    private var stopReview = false

    private fun pickResult(song: DapHub.SongState, onFinished: () -> Unit = {}) {
        val cached = DapHub.alternativesFor(song.key)
        if (cached == null) toast(getString(R.string.dap_pick_searching))
        HubController.scope.launch {
            val found = cached ?: run {
                val youtube = YtSearch.candidates(song.title, song.artist)
                val extra = ExtraSearch.candidates(this@DapActivity, song.title, song.artist)
                if (youtube == null && extra.isEmpty()) null else youtube.orEmpty() + extra
            }
            if (found.isNullOrEmpty()) {
                toast(getString(R.string.dap_pick_none))
                onFinished()
                return@launch
            }
            val wanted = DapMatch.Wanted(song.title, song.artist, song.durationSec)
            val ranked = found.distinctBy { it.videoId }
                .sortedWith(compareByDescending<DapMatch.Candidate> { it.videoId == song.videoId }.thenByDescending { DapMatch.evaluate(wanted, it).score })
                .take(10)
            showResultPicker(song, ranked, onFinished)
        }
    }

    /** A list of results with their thumbnails; tap to choose, long-press to watch on YouTube. */
    private fun showResultPicker(song: DapHub.SongState, ranked: List<DapMatch.Candidate>, onFinished: () -> Unit) {
        var chosen = false
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle((if (picking) "${reviewPosition.orEmpty()} · " else "") + getString(R.string.dap_paste_title, song.title))
            .setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton(R.string.dap_skip, null)
            .apply { if (picking) setNeutralButton(R.string.dap_stop_review) { _, _ -> stopReview = true } }
            .create()
        dialog.setOnDismissListener {
            if (stopReview) {
                stopReview = false
                picking = false
                fixButton.isEnabled = true
                fixButton.alpha = 1f
            } else if (!chosen) onFinished()
        }
        for (c in ranked) {
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF2A2A33.toInt())
            }
            val len = if (c.durationSec > 0) "%d:%02d".format(c.durationSec / 60, c.durationSec % 60) else "?"
            val diff = if (song.durationSec > 0 && c.durationSec > 0) " (%+d s)".format(c.durationSec - song.durationSec) else ""
            val source = DapSource.kindOf(c.videoId)
            val kind = if (source != null && source != DapSource.Kind.YOUTUBE) source.label
            else getString(if (c.kind == DapMatch.Kind.SONG) R.string.dap_kind_song else R.string.dap_kind_video)
            val text = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@DapActivity).apply {
                    this.text = if (c.videoId == song.videoId) getString(R.string.dap_current_pick, c.title) else c.title
                    setTextColor(0xFFFFFFFF.toInt())
                    textSize = 14f
                    maxLines = 2
                })
                addView(TextView(this@DapActivity).apply {
                    this.text = "${c.artist}\n$kind · $len$diff"
                    setTextColor(0xFFB8B8C8.toInt())
                    textSize = 12f
                })
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                isClickable = true
                addView(thumb, LinearLayout.LayoutParams(dp(112), dp(63)))
                addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
                setOnClickListener {
                    chosen = true
                    DapResolver.remember(this@DapActivity, c)
                    DapHub.useVideo(this@DapActivity, song.key, c.videoId, DapResolver.labelOf(c))
                    toast(getString(R.string.dap_paste_saved))
                    dialog.dismiss()
                    onFinished()
                }
                setOnLongClickListener { openVideo(c.videoId); true }
            }
            list.addView(row)
            HubController.scope.launch {
                val bmp = loadThumbnail(c.thumb ?: DapSource.thumbnail(c.videoId))
                if (bmp != null) thumb.setImageBitmap(bmp)
            }
        }
        list.addView(TextView(this).apply {
            text = getString(R.string.dap_pick_hint)
            setTextColor(0xFF8A8A9A.toInt())
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        })
        dialog.show()
    }

    private suspend fun loadThumbnail(url: String?): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        if (url == null) return@withContext null
        runCatching {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 6_000
            conn.readTimeout = 6_000
            try {
                if (conn.responseCode != 200) null
                else conn.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /** Goes through every song without a match, one result list after another. */
    private fun fixFailed() {
        if (picking) return  // a second tap must not start a second queue
        val queue = DapHub.ui.value.songs.filter { it.needsCheck }
            .sortedBy { if (it.phase == DapHub.Phase.FAILED) 0 else 1 }.toMutableList()
        if (queue.isEmpty()) return
        picking = true
        fixButton.isEnabled = false
        fixButton.alpha = 0.4f
        val total = queue.size
        fun next() {
            val song = queue.removeFirstOrNull()
            if (song == null || isFinishing) {
                picking = false
                fixButton.isEnabled = true
                fixButton.alpha = 1f
                return
            }
            reviewPosition = "${total - queue.size} / $total"
            pickResult(song) { next() }
        }
        next()
    }

    /** "12 / 120" while going through the queue, shown in the pick list title. */
    private var reviewPosition: String? = null

    private fun pasteLink(song: DapHub.SongState) {
        val input = EditText(this).apply {
            hint = getString(R.string.dap_paste_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            maxLines = 1
        }
        val holder = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(getString(R.string.dap_paste_title, song.title))
            .setView(holder)
            .setPositiveButton(R.string.dap_paste_save) { _, _ ->
                val ok = DapHub.setManualVideo(this, song.key, input.text.toString())
                toast(getString(if (ok) R.string.dap_paste_saved else R.string.dap_paste_bad))
            }
            .setNegativeButton(R.string.playlist_cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- permissions

    private fun bluetoothPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun withBluetooth(extra: Array<String> = emptyArray(), then: () -> Unit) {
        val missing = (bluetoothPermissions() + extra).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            then()
            return
        }
        pendingAfterPermission = then
        requestPermissions(missing.toTypedArray(), REQUEST_BLUETOOTH)
    }

    @Deprecated("Framework Activity results; this app has no AndroidX activity dependency.")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLUETOOTH) return
        val then = pendingAfterPermission
        pendingAfterPermission = null
        val granted = bluetoothPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (granted) then?.invoke() else toast(getString(R.string.dap_bt_denied))
    }

    /** Writes dap-export.json to the Downloads folder for the desktop tool. */
    private fun exportForPc() {
        val json = DapHub.exportForPc(this)
        if (json == null) {
            toast(getString(R.string.dap_export_none))
            return
        }
        val where = runCatching {
            val bytes = json.toByteArray(Charsets.UTF_8)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = contentResolver
                // Replace an earlier export instead of piling up "dap-export (1).json" copies.
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(EXPORT_NAME),
                )
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, EXPORT_NAME)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("no file")
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("cannot write")
                "Download/$EXPORT_NAME"
            } else {
                val file = File(getExternalFilesDir(null), EXPORT_NAME)
                file.writeBytes(bytes)
                file.absolutePath
            }
        }
        toast(where.fold({ getString(R.string.dap_export_done, it) }, { getString(R.string.dap_export_failed, it.message ?: "") }))
    }

    private fun toast(text: CharSequence) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQUEST_BLUETOOTH = 61
        const val EXPORT_NAME = "dap-export.json"
    }
}
