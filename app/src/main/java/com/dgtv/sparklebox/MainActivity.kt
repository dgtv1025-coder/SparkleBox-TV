package com.dgtv.sparklebox

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class Channel(
    val chNo: String,
    val name: String,
    val group: String,
    val logo: String,
    val tvgId: String,
    val url: String,
    val clearKeyId: String? = null,
    val clearKeySecret: String? = null,
    val userAgent: String? = null,
    val referer: String? = null,
    val cookie: String? = null
)

data class EpgProgram(
    val start: Long,
    val stop: Long,
    val title: String
)

private data class ChannelRowItem(
    val channel: Channel,
    val effChNo: String,
    val nowTitle: String?
)

class MainActivity : AppCompatActivity() {

    private var playerView: PlayerView? = null
    private var dthInfoBar: View? = null
    private var guideOverlay: View? = null
    private var rvCategories: RecyclerView? = null
    private var rvChannels: RecyclerView? = null
    private var etSearch: EditText? = null
    private var tvNumpadOsd: TextView? = null
    private var tvChCount: TextView? = null

    private var player: ExoPlayer? = null
    private val allChannels = mutableListOf<Channel>()
    private var filteredChannels = listOf<Channel>()
    private var categories = listOf("All")
    private var selectedCategory = "All"
    private var currentChannel: Channel? = null
    private var initialChannelPlayed = false
    private val epgMap = mutableMapOf<String, List<EpgProgram>>()
    private var channelAdapter: ChannelListAdapter? = null

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val sharedCookies = ConcurrentHashMap<String, String>()

    private val okHttpClient = OkHttpClient.Builder()
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                cookies.forEach { sharedCookies[it.name] = it.value }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                return sharedCookies.map { (k, v) ->
                    Cookie.Builder()
                        .name(k)
                        .value(v)
                        .domain(url.host)
                        .path("/")
                        .build()
                }
            }
        })
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private var digitBuffer = ""
    private val hideDthRunnable = Runnable { dthInfoBar?.visibility = View.GONE }
    private val commitDigitsRunnable = Runnable {
        val target = digitBuffer.trimStart('0').ifEmpty { "0" }
        digitBuffer = ""
        tvNumpadOsd?.visibility = View.GONE
        val found = findChannelByNumber(target)
        if (found != null) {
            playChannel(found, true)
        } else {
            Toast.makeText(this, "Channel $target not found", Toast.LENGTH_SHORT).show()
        }
    }

    private val epgRefreshRunnable = object : Runnable {
        override fun run() {
            if (epgMap.isNotEmpty()) {
                refreshChannelRows()
                currentChannel?.let { updateDthBar(it) }
            }
            handler.postDelayed(this, 60_000L)
        }
    }

    private fun viewByName(id: String): View? {
        val resId = resources.getIdentifier(id, "id", packageName)
        return if (resId != 0) findViewById(resId) else null
    }

    private fun setTxt(id: String, v: String) {
        (viewByName(id) as? TextView)?.text = v
    }

    private fun channelKey(ch: Channel): String = "${ch.name}|${ch.url}"

    private fun prefs() = getSharedPreferences("sb_prefs", MODE_PRIVATE)

    private fun saveLastChannel(ch: Channel) {
        prefs().edit().putString("last_channel_key", channelKey(ch)).apply()
    }

    private fun getStartupMode(): String = prefs().getString("startup_mode", "LAST") ?: "LAST"

    private fun setStartupMode(mode: String) {
        prefs().edit().putString("startup_mode", mode).apply()
    }

    private fun getSelectedStartChannelKey(): String? = prefs().getString("selected_start_channel_key", null)

    private fun setSelectedStartChannelKey(key: String?) {
        prefs().edit().putString("selected_start_channel_key", key).apply()
    }

    private fun pickStartupChannel(): Channel? {
        if (allChannels.isEmpty()) return null
        val mode = getStartupMode()
        if (mode == "SELECTED") {
            val selKey = getSelectedStartChannelKey()
            allChannels.find { channelKey(it) == selKey }?.let { return it }
        }
        val lastKey = prefs().getString("last_channel_key", null)
        allChannels.find { channelKey(it) == lastKey }?.let { return it }
        return allChannels[0]
    }

    private fun customMap(): MutableMap<String, String> {
        return mutableMapOf<String, String>().apply {
            runCatching {
                val raw = prefs().getString("custom_ch_nos", "{}") ?: "{}"
                val obj = JSONObject(raw)
                obj.keys().forEach { put(it, obj.getString(it)) }
            }
        }
    }

    private fun effChNo(ch: Channel): String {
        return customMap()[channelKey(ch)] ?: ch.chNo
    }

    private fun findChannelByNumber(rawInput: String): Channel? {
        val clean = rawInput.trim()
        if (clean.isEmpty()) return null
        val trimmedZero = clean.trimStart('0').ifEmpty { "0" }
        val width = maxOf(3, clean.length, trimmedZero.length)
        return allChannels.find { ch ->
            val num = effChNo(ch).trim()
            num.equals(clean, ignoreCase = true) ||
                num.trimStart('0').ifEmpty { "0" } == trimmedZero ||
                num.padStart(width, '0') == trimmedZero.padStart(width, '0')
        }
    }

    private fun applyChannelNumberChange(ch: Channel, newNumber: String?) {
        val cleanNum = newNumber?.trim()?.trimStart('0')?.ifEmpty { "0" }
        val m = customMap()
        val key = channelKey(ch)
        if (cleanNum.isNullOrBlank()) {
            m.remove(key)
        } else {
            m[key] = cleanNum
        }
        prefs()
            .edit()
            .putString("custom_ch_nos", JSONObject(m as Map<*, *>).toString())
            .apply()

        filterChannels(scrollToKey = key)
        if (currentChannel?.url == ch.url && currentChannel?.name == ch.name) {
            updateDthBar(ch)
        }
        val shownNum = cleanNum ?: ch.chNo
        Toast.makeText(this, "${ch.name} → Ch $shownNum", Toast.LENGTH_SHORT).show()
    }

    private fun showChMenu(ch: Channel) {
        val hasCustom = customMap().containsKey(channelKey(ch))
        val opts = mutableListOf<String>().apply {
            add("Change Channel Number")
            add("Set as Startup Channel")
            if (hasCustom) add("Reset Channel Number (${ch.chNo})")
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("${effChNo(ch)} • ${ch.name}")
            .setItems(opts) { _, w ->
                val chosen = opts[w]
                when {
                    chosen.startsWith("Change Channel Number") -> {
                        val et = EditText(this).apply {
                            hint = "New channel number"
                            inputType = InputType.TYPE_CLASS_NUMBER
                            setText(effChNo(ch))
                            setSelection(text.length)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Change Channel Number")
                            .setView(et)
                            .setPositiveButton("Save") { _, _ ->
                                val valText = et.text.toString().trim()
                                if (valText.isNotEmpty()) {
                                    applyChannelNumberChange(ch, valText)
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    chosen.startsWith("Set as Startup Channel") -> {
                        setSelectedStartChannelKey(channelKey(ch))
                        setStartupMode("SELECTED")
                        Toast.makeText(this, "Startup channel: ${ch.name}", Toast.LENGTH_SHORT).show()
                    }
                    chosen.startsWith("Reset Channel Number") -> {
                        applyChannelNumberChange(ch, null)
                    }
                }
            }
            .show()
    }

    private fun showStartupSettingsDialog() {
        if (allChannels.isEmpty()) {
            Toast.makeText(this, "Load a playlist first", Toast.LENGTH_SHORT).show()
            return
        }
        val modes = arrayOf("Last Watched Channel", "Selected Channel")
        var tempModeIdx = if (getStartupMode() == "SELECTED") 1 else 0
        var tempSelectedIdx = allChannels.indexOfFirst {
            channelKey(it) == getSelectedStartChannelKey()
        }.coerceAtLeast(0)

        val channelLabels = allChannels.map { "${effChNo(it)} - ${it.name}" }.toTypedArray()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val tvModeTitle = TextView(this).apply {
            text = "When App Opens:"
            textSize = 14f
            setPadding(0, 0, 0, 8)
        }

        val spStartupMode = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                modes
            )
            setSelection(tempModeIdx)
        }

        val btnPickChannel = Button(this).apply {
            text = "Select Channel: ${channelLabels[tempSelectedIdx]}"
            visibility = if (tempModeIdx == 1) View.VISIBLE else View.GONE
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Choose Startup Channel")
                    .setSingleChoiceItems(channelLabels, tempSelectedIdx) { dlg, which ->
                        tempSelectedIdx = which
                        text = "Select Channel: ${channelLabels[tempSelectedIdx]}"
                        dlg.dismiss()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }

        spStartupMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                tempModeIdx = pos
                btnPickChannel.visibility = if (pos == 1) View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        box.addView(tvModeTitle)
        box.addView(spStartupMode)
        box.addView(btnPickChannel)

        AlertDialog.Builder(this)
            .setTitle("Startup Channel Settings")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                if (tempModeIdx == 1) {
                    val ch = allChannels[tempSelectedIdx]
                    setSelectedStartChannelKey(channelKey(ch))
                    setStartupMode("SELECTED")
                    Toast.makeText(this, "Saved: ${ch.name}", Toast.LENGTH_SHORT).show()
                } else {
                    setStartupMode("LAST")
                    Toast.makeText(this, "Saved: Last Watched Channel", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private val pickM3uFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            runCatching {
                val t = contentResolver.openInputStream(it)
                    ?.bufferedReader()
                    ?.use { r -> r.readText() } ?: ""
                if (t.contains("#EXTINF")) {
                    prefs()
                        .edit()
                        .putString("source_mode", "M3U")
                        .putString("cached_m3u", t)
                        .apply()
                    loadChannelList(StreamHelper.parseM3u(t))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowInsetsControllerCompat(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            playerView = findViewById(R.id.playerView)
            playerView?.useController = false
            dthInfoBar = viewByName("dthInfoBar")
            guideOverlay = viewByName("guideOverlay")
            guideOverlay?.visibility = View.GONE

            rvCategories = viewByName("rvCategories") as? RecyclerView
            rvCategories?.layoutManager = LinearLayoutManager(this)
            rvChannels = viewByName("rvChannels") as? RecyclerView
            rvChannels?.layoutManager = LinearLayoutManager(this)
            rvChannels?.setHasFixedSize(true)
            etSearch = viewByName("etSearch") as? EditText
            tvNumpadOsd = viewByName("tvNumpadOsd") as? TextView
            tvChCount = viewByName("tvChCount") as? TextView

            viewByName("btnPlaylistSetup")?.setOnClickListener { showSetupDialog() }
            viewByName("btnSettings")?.setOnClickListener { showStartupSettingsDialog() }
            viewByName("btnStartupSettings")?.setOnClickListener { showStartupSettingsDialog() }
            viewByName("btnOpenGuide")?.setOnClickListener { setGuideVisible(true) }
            viewByName("btnGuide")?.setOnClickListener { setGuideVisible(true) }
            viewByName("tvGuideBtn")?.setOnClickListener { setGuideVisible(true) }
            viewByName("btnNumpadTrigger")?.setOnClickListener { showNumpadDialog() }
            viewByName("btnCloseGuide")?.setOnClickListener { setGuideVisible(false) }

            playerView?.setOnClickListener {
                if (guideOverlay?.visibility == View.VISIBLE) {
                    setGuideVisible(false)
                } else {
                    showDthBar()
                }
            }

            etSearch?.addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = filterChannels()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })

            setupAdapters()
            handler.postDelayed(epgRefreshRunnable, 60_000L)

            val p = prefs()
            val mode = p.getString("source_mode", "M3U") ?: "M3U"
            val cached = p.getString("cached_m3u", null)
            val m3u = p.getString("m3u_url", null)
            val epg = p.getString("epg_url", null)

            if (!cached.isNullOrEmpty() && mode == "M3U") {
                loadChannelList(StreamHelper.parseM3u(cached))
            }

            when (mode) {
                "XTREAM" -> {
                    val host = p.getString("xc_host", "") ?: ""
                    val user = p.getString("xc_user", "") ?: ""
                    val pass = p.getString("xc_pass", "") ?: ""
                    if (host.isNotEmpty() && user.isNotEmpty() && pass.isNotEmpty()) {
                        fetchXtreamCodes(host, user, pass)
                    } else if (cached.isNullOrEmpty()) {
                        showSetupDialog()
                    }
                }
                "STALKER" -> {
                    val host = p.getString("mac_host", "") ?: ""
                    val mac = p.getString("mac_addr", "") ?: ""
                    if (host.isNotEmpty() && mac.isNotEmpty()) {
                        fetchStalkerPortal(host, mac)
                    } else if (cached.isNullOrEmpty()) {
                        showSetupDialog()
                    }
                }
                else -> {
                    if (!m3u.isNullOrEmpty()) fetchM3u(m3u) else if (cached.isNullOrEmpty()) showSetupDialog()
                }
            }

            if (!epg.isNullOrEmpty()) fetchEpg(epg)
        } catch (e: Exception) {
            Toast.makeText(this, "Init Error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showSetupDialog() {
        val p = prefs()
        val modes = arrayOf("M3U Playlist", "Xtream Codes", "Stalker MAC Portal")
        val curModeIdx = when (p.getString("source_mode", "M3U")) {
            "XTREAM" -> 1
            "STALKER" -> 2
            else -> 0
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val spMode = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                modes
            )
            setSelection(curModeIdx)
        }

        val etHost = EditText(this).apply {
            hint = "Portal / M3U URL"
            setText(
                when (curModeIdx) {
                    1 -> p.getString("xc_host", "")
                    2 -> p.getString("mac_host", "")
                    else -> p.getString("m3u_url", "https://lodalahsun.com/")
                }
            )
        }

        val etUserOrMac = EditText(this).apply {
            hint = "Xtream Username OR MAC (00:1A:79:...)"
            setText(
                if (curModeIdx == 2) p.getString("mac_addr", "")
                else p.getString("xc_user", "")
            )
        }

        val etPass = EditText(this).apply {
            hint = "Xtream Password (only for Xtream)"
            setText(p.getString("xc_pass", ""))
        }

        val btnLoc = Button(this).apply {
            text = "Pick Local .m3u File"
            setOnClickListener { pickM3uFile.launch("*/*") }
        }

        val btnStartupOpt = Button(this).apply {
            text = "Startup Channel Settings"
            setOnClickListener { showStartupSettingsDialog() }
        }

        val etEpg = EditText(this).apply {
            hint = "XMLTV EPG URL (Optional)"
            setText(p.getString("epg_url", ""))
        }

        spMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                when (pos) {
                    0 -> {
                        etHost.hint = "M3U URL"
                        etHost.setText(p.getString("m3u_url", "https://lodalahsun.com/"))
                        etUserOrMac.visibility = View.GONE
                        etPass.visibility = View.GONE
                        btnLoc.visibility = View.VISIBLE
                    }
                    1 -> {
                        etHost.hint = "Xtream Host URL (http://...)"
                        etHost.setText(p.getString("xc_host", ""))
                        etUserOrMac.hint = "Username"
                        etUserOrMac.setText(p.getString("xc_user", ""))
                        etUserOrMac.visibility = View.VISIBLE
                        etPass.visibility = View.VISIBLE
                        btnLoc.visibility = View.GONE
                    }
                    2 -> {
                        etHost.hint = "Stalker Portal URL (http://...)"
                        etHost.setText(p.getString("mac_host", ""))
                        etUserOrMac.hint = "MAC Address (00:1A:79:XX:XX:XX)"
                        etUserOrMac.setText(p.getString("mac_addr", ""))
                        etUserOrMac.visibility = View.VISIBLE
                        etPass.visibility = View.GONE
                        btnLoc.visibility = View.GONE
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        box.addView(spMode)
        box.addView(etHost)
        box.addView(etUserOrMac)
        box.addView(etPass)
        box.addView(btnLoc)
        box.addView(btnStartupOpt)
        box.addView(etEpg)

        AlertDialog.Builder(this)
            .setTitle("Source & EPG Setup")
            .setView(box)
            .setPositiveButton("Load") { _, _ ->
                val hostVal = etHost.text.toString().trim()
                val uOrMac = etUserOrMac.text.toString().trim()
                val passVal = etPass.text.toString().trim()
                val epgVal = etEpg.text.toString().trim()
                val ed = p.edit().putString("epg_url", epgVal)

                when (spMode.selectedItemPosition) {
                    1 -> {
                        ed.putString("source_mode", "XTREAM")
                            .putString("xc_host", hostVal)
                            .putString("xc_user", uOrMac)
                            .putString("xc_pass", passVal)
                            .apply()
                        fetchXtreamCodes(hostVal, uOrMac, passVal)
                    }
                    2 -> {
                        ed.putString("source_mode", "STALKER")
                            .putString("mac_host", hostVal)
                            .putString("mac_addr", uOrMac.uppercase(Locale.US))
                            .apply()
                        fetchStalkerPortal(hostVal, uOrMac.uppercase(Locale.US))
                    }
                    else -> {
                        ed.putString("source_mode", "M3U")
                            .putString("m3u_url", hostVal)
                            .apply()
                        fetchM3u(hostVal)
                    }
                }
                if (epgVal.isNotEmpty()) fetchEpg(epgVal)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().removeSuffix("/")
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun httpGet(url: String, extraHeaders: Map<String, String> = emptyMap()): String {
        val b = Request.Builder()
            .url(url)
            .header("User-Agent", extraHeaders["User-Agent"] ?: "SparkleTV/2.0 (Linux;Android 13)")
        extraHeaders.forEach { (k, v) ->
            if (k != "User-Agent") b.header(k, v)
        }
        return okHttpClient.newCall(b.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw Exception("HTTP ${resp.code}")
            }
            resp.body?.string() ?: ""
        }
    }

    private fun fetchM3u(url: String) {
        if (url.isEmpty()) return
        Toast.makeText(this, "Syncing M3U...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val body = httpGet(url)
                handler.post {
                    if (body.contains("#EXTINF")) {
                        prefs()
                            .edit()
                            .putString("cached_m3u", body)
                            .apply()
                        loadChannelList(StreamHelper.parseM3u(body))
                    } else {
                        Toast.makeText(this, "Invalid M3U (0 CH)", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(this, "M3U Error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun fetchXtreamCodes(rawHost: String, user: String, pass: String) {
        if (rawHost.isEmpty() || user.isEmpty() || pass.isEmpty()) return
        Toast.makeText(this, "Syncing Xtream Codes...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val base = normalizeBaseUrl(rawHost)
                val encU = URLEncoder.encode(user, "UTF-8")
                val encP = URLEncoder.encode(pass, "UTF-8")

                val catMap = mutableMapOf<String, String>()
                runCatching {
                    val catRaw = httpGet("$base/player_api.php?username=$encU&password=$encP&action=get_live_categories")
                    val arr = JSONArray(catRaw)
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("category_id")
                        val name = obj.optString("category_name").ifEmpty { "Live TV" }
                        if (id.isNotEmpty()) catMap[id] = name
                    }
                }

                val streamsRaw = httpGet("$base/player_api.php?username=$encU&password=$encP&action=get_live_streams")
                val arr = JSONArray(streamsRaw)
                val list = mutableListOf<Channel>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val streamId = obj.optString("stream_id")
                    if (streamId.isEmpty()) continue
                    val name = obj.optString("name").ifEmpty { "Channel ${i + 1}" }
                    val catId = obj.optString("category_id")
                    val group = catMap[catId] ?: obj.optString("category_name").ifEmpty { "Live TV" }
                    val logo = obj.optString("stream_icon")
                    val epgId = obj.optString("epg_channel_id")
                    val url = "$base/live/$encU/$encP/$streamId.ts"
                    list.add(
                        Channel(
                            chNo = (i + 1).toString(),
                            name = name,
                            group = group,
                            logo = logo,
                            tvgId = epgId,
                            url = url
                        )
                    )
                }

                handler.post {
                    if (list.isNotEmpty()) {
                        loadChannelList(list)
                    } else {
                        Toast.makeText(this, "Xtream: 0 live channels", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(this, "Xtream Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchStalkerPortal(rawHost: String, rawMac: String) {
        if (rawHost.isEmpty() || rawMac.isEmpty()) return
        Toast.makeText(this, "Connecting Stalker Portal...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val base = normalizeBaseUrl(rawHost)
                val mac = rawMac.trim().uppercase(Locale.US)
                val encMac = URLEncoder.encode(mac, "UTF-8")
                val headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stb app 4.6.2",
                    "Cookie" to "mac=$encMac; stb_lang=en; timezone=Asia%2FKolkata"
                )

                val portalEndpoints = listOf(
                    "$base/stalker_portal/server/load.php",
                    "$base/c/server/load.php",
                    "$base/server/load.php"
                )

                var endpoint: String? = null
                var token = ""
                for (ep in portalEndpoints) {
                    val hsUrl = "$ep?type=stb&action=handshake&token=&mac=$encMac&JsHttpRequest=1-xml"
                    val body = runCatching { httpGet(hsUrl, headers) }.getOrNull() ?: continue
                    val jsonPart = body.substringAfter("/*-secure-", body).substringBeforeLast("-*/", body).trim()
                    val t = runCatching {
                        JSONObject(jsonPart).optJSONObject("js")?.optString("token") ?: ""
                    }.getOrDefault("")
                    if (t.isNotEmpty()) {
                        endpoint = ep
                        token = t
                        break
                    }
                }

                if (endpoint == null || token.isEmpty()) {
                    throw Exception("Handshake token failed")
                }

                val authHeaders = headers + mapOf("Authorization" to "Bearer $token")
                runCatching {
                    httpGet(
                        "$endpoint?type=stb&action=get_profile&hd=1&ver=ImageDescription:\%200.2.18-r14-pub-250&num_banks=2&mac=$encMac&JsHttpRequest=1-xml",
                        authHeaders
                    )
                }

                val genreMap = mutableMapOf<String, String>()
                runCatching {
                    val gUrl = "$endpoint?type=itv&action=get_genres&mac=$encMac&JsHttpRequest=1-xml"
                    val gRaw = httpGet(gUrl, authHeaders)
                    val gJson = JSONObject(gRaw.substringAfter("/*-secure-", gRaw).substringBeforeLast("-*/", gRaw).trim())
                    val gObj = gJson.optJSONObject("js")
                    if (gObj != null) {
                        gObj.keys().forEach { k ->
                            val item = gObj.optJSONObject(k)
                            val title = item?.optString("title")
                            if (!title.isNullOrEmpty()) genreMap[k] = title
                        }
                    }
                }

                val chUrl = "$endpoint?type=itv&action=get_all_channels&mac=$encMac&JsHttpRequest=1-xml"
                val chRaw = httpGet(chUrl, authHeaders)
                val chJson = JSONObject(chRaw.substringAfter("/*-secure-", chRaw).substringBeforeLast("-*/", chRaw).trim())
                val jsObj = chJson.optJSONObject("js")
                val dataArr = jsObj?.optJSONArray("data")

                val list = mutableListOf<Channel>()
                if (dataArr != null) {
                    for (i in 0 until dataArr.length()) {
                        val item = dataArr.optJSONObject(i) ?: continue
                        val name = item.optString("name").ifEmpty { "Channel ${i + 1}" }
                        val cmd = item.optString("cmd")
                        val streamUrl = cmd.removePrefix("ffmpeg ").trim().substringBefore(" ")
                        if (streamUrl.isEmpty()) continue
                        val gid = item.optString("tv_genre_id")
                        val group = genreMap[gid] ?: "Stalker TV"
                        val logo = item.optString("logo").let { lg ->
                            if (lg.isNotEmpty() && !lg.startsWith("http")) "$base$lg" else lg
                        }
                        val chNum = item.optString("number").ifEmpty { (i + 1).toString() }
                        list.add(
                            Channel(
                                chNo = chNum,
                                name = name,
                                group = group,
                                logo = logo,
                                tvgId = item.optString("xmltv_id"),
                                url = streamUrl,
                                userAgent = headers["User-Agent"],
                                referer = "$base/",
                                cookie = "mac=$encMac; token=$token"
                            )
                        )
                    }
                }

                handler.post {
                    if (list.isNotEmpty()) {
                        loadChannelList(list)
                    } else {
                        Toast.makeText(this, "Stalker: 0 channels returned", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    Toast.makeText(this, "Stalker Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun loadChannelList(channels: List<Channel>) {
        runCatching {
            allChannels.clear()
            allChannels.addAll(channels)
            tvChCount?.text = "${allChannels.size} CH"
            categories = listOf("All") + allChannels.map { it.group }.distinct()
            selectedCategory = "All"
            rvCategories?.adapter?.notifyDataSetChanged()
            filterChannels()
            if (allChannels.isNotEmpty() && !initialChannelPlayed) {
                initialChannelPlayed = true
                pickStartupChannel()?.let { playChannel(it, closeGuide = false) }
            }
        }.onFailure {
            Toast.makeText(this, "List Error: ${it.message}", Toast.LENGTH_LONG).show()
        }
    
