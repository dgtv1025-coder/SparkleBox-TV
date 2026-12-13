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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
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
    private val epgMap = mutableMapOf<String, List<EpgProgram>>()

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
        val found = allChannels.find {
            effChNo(it) == target ||
                effChNo(it).padStart(3, '0') == target.padStart(3, '0')
        }
        if (found != null) {
            playChannel(found, true)
        } else {
            Toast.makeText(this, "Channel $target not found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun viewByName(id: String): View? {
        val resId = resources.getIdentifier(id, "id", packageName)
        return if (resId != 0) findViewById(resId) else null
    }

    private fun setTxt(id: String, v: String) {
        (viewByName(id) as? TextView)?.text = v
    }

    private fun customMap(): MutableMap<String, String> {
        return mutableMapOf<String, String>().apply {
            runCatching {
                val raw = getSharedPreferences("sb_prefs", MODE_PRIVATE)
                    .getString("custom_ch_nos", "{}") ?: "{}"
                val obj = JSONObject(raw)
                obj.keys().forEach { put(it, obj.getString(it)) }
            }
        }
    }

    private fun effChNo(ch: Channel): String {
        return customMap()["${ch.name}|${ch.url}"] ?: ch.chNo
    }

    private fun saveChNo(ch: Channel, n: String?) {
        val m = customMap()
        val key = "${ch.name}|${ch.url}"
        if (n.isNullOrBlank()) m.remove(key) else m[key] = n.trim()
        getSharedPreferences("sb_prefs", MODE_PRIVATE)
            .edit()
            .putString("custom_ch_nos", JSONObject(m as Map<*, *>).toString())
            .apply()
    }

    private fun showChMenu(ch: Channel) {
        val hasCustom = customMap().containsKey("${ch.name}|${ch.url}")
        val opts = if (hasCustom) {
            arrayOf("Change Channel Number", "Reset Channel Number (${ch.chNo})")
        } else {
            arrayOf("Change Channel Number")
        }
        AlertDialog.Builder(this)
            .setTitle(ch.name)
            .setItems(opts) { _, w ->
                if (w == 0) {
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
                                saveChNo(ch, valText)
                                filterChannels()
                                if (currentChannel?.url == ch.url) updateDthBar(ch)
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    saveChNo(ch, null)
                    filterChannels()
                    if (currentChannel?.url == ch.url) updateDthBar(ch)
                }
            }
            .show()
    }

    private val pickM3uFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            runCatching {
                val t = contentResolver.openInputStream(it)
                    ?.bufferedReader()
                    ?.use { r -> r.readText() } ?: ""
                if (t.contains("#EXTINF")) {
                    getSharedPreferences("sb_prefs", MODE_PRIVATE)
                        .edit()
                        .putString("cached_m3u", t)
                        .apply()
                    loadParsedM3u(t)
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
            rvCategories = viewByName("rvCategories") as? RecyclerView
            rvCategories?.layoutManager = LinearLayoutManager(this)
            rvChannels = viewByName("rvChannels") as? RecyclerView
            rvChannels?.layoutManager = LinearLayoutManager(this)
            etSearch = viewByName("etSearch") as? EditText
            tvNumpadOsd = viewByName("tvNumpadOsd") as? TextView
            tvChCount = viewByName("tvChCount") as? TextView

            viewByName("btnPlaylistSetup")?.setOnClickListener { showSetupDialog() }
            viewByName("btnNumpadTrigger")?.setOnClickListener { showNumpadDialog() }
            viewByName("btnCloseGuide")?.setOnClickListener { setGuideVisible(false) }
            playerView?.setOnClickListener {
                if (guideOverlay?.visibility == View.VISIBLE) {
                    setGuideVisible(false)
                } else if (dthInfoBar?.visibility == View.VISIBLE) {
                    setGuideVisible(true)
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
            val p = getSharedPreferences("sb_prefs", MODE_PRIVATE)
            val cached = p.getString("cached_m3u", null)
            val m3u = p.getString("m3u_url", null)
            val epg = p.getString("epg_url", null)
            if (!cached.isNullOrEmpty()) loadParsedM3u(cached)
            if (!m3u.isNullOrEmpty()) fetchM3u(m3u) else if (cached.isNullOrEmpty()) showSetupDialog()
            if (!epg.isNullOrEmpty()) fetchEpg(epg)
        } catch (e: Exception) {
            Toast.makeText(this, "Init Error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showSetupDialog() {
        val p = getSharedPreferences("sb_prefs", MODE_PRIVATE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val etM3u = EditText(this).apply {
            hint = "M3U URL"
            setText(p.getString("m3u_url", "https://iptv-org.github.io/iptv/countries/in.m3u"))
        }
        val btnLoc = Button(this).apply {
            text = "Pick Local .m3u File"
            setOnClickListener { pickM3uFile.launch("*/*") }
        }
        val etEpg = EditText(this).apply {
            hint = "XMLTV EPG URL (Optional)"
            setText(p.getString("epg_url", ""))
        }
        box.addView(etM3u)
        box.addView(btnLoc)
        box.addView(etEpg)
        AlertDialog.Builder(this)
            .setTitle("Playlist & EPG")
            .setView(box)
            .setPositiveButton("Load") { _, _ ->
                val u = etM3u.text.toString().trim()
                val e = etEpg.text.toString().trim()
                p.edit().putString("m3u_url", u).putString("epg_url", e).apply()
                fetchM3u(u)
                fetchEpg(e)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fetchM3u(url: String) {
        if (url.isEmpty()) return
        Toast.makeText(this, "Syncing Channels...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "SparkleTV/2.0 (Linux;Android 13)")
                    .build()
                val body = okHttpClient.newCall(req).execute().body?.string() ?: ""
                handler.post {
                    if (body.contains("#EXTINF")) {
                        getSharedPreferences("sb_prefs", MODE_PRIVATE)
                            .edit()
                            .putString("cached_m3u", body)
                            .apply()
                        loadParsedM3u(body)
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

    private fun loadParsedM3u(raw: String) {
        runCatching {
            allChannels.clear()
            allChannels.addAll(StreamHelper.parseM3u(raw))
            tvChCount?.text = "${allChannels.size} CH"
            categories = listOf("All") + allChannels.map { it.group }.distinct()
            selectedCategory = "All"
            rvCategories?.adapter?.notifyDataSetChanged()
            filterChannels()
            if (allChannels.isNotEmpty() && currentChannel == null) {
                playChannel(allChannels[0], false)
            }
        }.onFailure {
            Toast.makeText(this, "Parse Error: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun fetchEpg(url: String) {
        if (url.isEmpty()) return
        executor.execute {
            val parsed = StreamHelper.parseXmltv(url)
            if (parsed.isNotEmpty()) {
                handler.post {
                    epgMap.clear()
                    epgMap.putAll(parsed)
                    viewByName("tvEpgBadge")?.visibility = View.VISIBLE
                    filterChannels()
                    currentChannel?.let { updateDthBar(it) }
                }
            }
        }
    }

    private fun toB64(hex: String): String {
        val c = hex.replace("-", "").trim()
        return if (
            c.length == 32 &&
            c.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        ) {
            val bytes = ByteArray(16) { i ->
                c.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            Base64.encodeToString(
                bytes,
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )
        } else {
            hex.replace("+", "-").replace("/", "_").replace("=", "")
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildDrm(ch: Channel): DefaultDrmSessionManager? {
        if (ch.clearKeyId.isNullOrEmpty()) return null
        return try {
            val arr = JSONArray()
            if (ch.clearKeySecret == "MULTI" || ch.clearKeyId.contains(":")) {
                ch.clearKeyId.split(",").forEach { p ->
                    p.trim().split(":").takeIf { it.size == 2 }?.let {
                        val a = toB64(it[0])
                        val b = toB64(it[1])
                        arr.put(JSONObject().put("kty", "oct").put("kid", a).put("k", b))
                        arr.put(JSONObject().put("kty", "oct").put("kid", b).put("k", a))
                    }
                }
            } else if (!ch.clearKeySecret.isNullOrEmpty()) {
                val a = toB64(ch.clearKeyId)
                val b = toB64(ch.clearKeySecret)
                arr.put(JSONObject().put("kty", "oct").put("kid", a).put("k", b))
                arr.put(JSONObject().put("kty", "oct").put("kid", b).put("k", a))
            }
            if (arr.length() == 0) return null
            val payload = JSONObject()
                .put("keys", arr)
                .put("type", "temporary")
                .toString()
                .toByteArray()
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(true)
                .setPlayClearSamplesWithoutKeys(true)
                .build(LocalMediaDrmCallback(payload))
        } catch (_: Exception) {
            null
        }
    }

    @OptIn(UnstableApi::class)
    private fun sparkleDataSourceFactory(
        ch: Channel,
        altHostMode: Boolean = false
    ): DataSource.Factory {
        val ua = if (altHostMode) {
            "Mozilla/5.0 (Linux; Android 13; SM-S918B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        } else {
            ch.userAgent ?: "plaYtv/7.1.3 (Linux;Android 13) ExoPlayerLib/2.11.7"
        }
        val baseFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(15000)

        return DataSource.Factory {
            val ds = baseFactory.createDataSource()
            object : DataSource {
                override fun addTransferListener(tl: TransferListener) = ds.addTransferListener(tl)

                override fun open(dataSpec: DataSpec): Long {
                    val host = dataSpec.uri.host ?: ""
                    val scheme = dataSpec.uri.scheme ?: "https"
                    val headers = mutableMapOf(
                        "Accept" to "*/*",
                        "Connection" to "keep-alive"
                    )
                    if (altHostMode && host.isNotEmpty()) {
                        headers["Referer"] = "$scheme://$host/"
                        headers["Origin"] = "$scheme://$host"
                    } else {
                        ch.referer?.takeIf { it.isNotEmpty() }?.let {
                            headers["Referer"] = it
                        }
                    }
                    val cookieParts = mutableListOf<String>()
                    ch.cookie?.takeIf { it.isNotEmpty() }?.let { cookieParts.add(it) }
                    if (sharedCookies.isNotEmpty()) {
                        cookieParts.add(
                            sharedCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                        )
                    }
                    if (cookieParts.isNotEmpty()) {
                        headers["Cookie"] = cookieParts.joinToString("; ")
                    }
                    headers.forEach { (k, v) -> ds.setRequestProperty(k, v) }
                    val len = ds.open(dataSpec)
                    ds.responseHeaders["Set-Cookie"]?.forEach { rawCookie ->
                        val pair = rawCookie.substringBefore(";").trim()
                        val eq = pair.indexOf("=")
                        if (eq > 0) {
                            sharedCookies[pair.substring(0, eq).trim()] =
                                pair.substring(eq + 1).trim()
                        }
                    }
                    return len
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int) =
                    ds.read(buffer, offset, length)

                override fun getUri() = ds.uri
                override fun getResponseHeaders() = ds.responseHeaders
                override fun close() = ds.close()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun playChannel(
        ch: Channel,
        closeGuide: Boolean,
        forcedMime: String? = null,
        altHostMode: Boolean = false,
        step: Int = 0,
        forceSoftwareDecoder: Boolean = false,
    ) {
        try {
            currentChannel = ch
            player?.release()

            val codecSelector = if (forceSoftwareDecoder) {
                MediaCodecSelector { mimeType, reqSec, reqTun ->
                    MediaCodecSelector.DEFAULT
                        .getDecoderInfos(mimeType, reqSec, reqTun)
                        .filter {
                            val n = it.name.lowercase()
                            n.contains("c2.android.") ||
                                n.contains("omx.google.") ||
                                it.softwareOnly
                        }
                }
            } else {
                MediaCodecSelector.DEFAULT
            }

            val rf = DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true)
                .setMediaCodecSelector(codecSelector)

            val mf = DefaultMediaSourceFactory(this)
                .setDataSourceFactory(sparkleDataSourceFactory(ch, altHostMode))
                .apply {
                    buildDrm(ch)?.let { d ->
                        setDrmSessionManagerProvider { d }
                    }
                }

            val mime = forcedMime ?: when {
                ch.url.contains(".m3u8", true) -> MimeTypes.APPLICATION_M3U8
                ch.url.contains(".mpd", true) -> MimeTypes.APPLICATION_MPD
                else -> null
            }

            val mediaItem = MediaItem.Builder()
                .setUri(ch.url)
                .apply { mime?.let { setMimeType(it) } }
                .build()

            player = ExoPlayer.Builder(this, rf)
                .setMediaSourceFactory(mf)
                .build()
                .also { exo ->
                    playerView?.player = exo
                    exo.setMediaItem(mediaItem)
                    exo.prepare()
                    exo.playWhenReady = true

                    exo.addListener(object : Player.Listener {
                        override fun onVideoSizeChanged(v: VideoSize) {
                            if (v.width > 0) {
                                setTxt("tvDthRes", "${v.width}X${v.height}P")
                            }
                        }

                        override fun onPlayerError(e: PlaybackException) {
                            if (
                                e.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED &&
                                !forceSoftwareDecoder
                            ) {
                                playChannel(ch, false, forcedMime, altHostMode, step, true)
                                return
                            }

                            if (
                                e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                                e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                            ) {
                                when (step) {
                                    0 -> {
                                        playChannel(
                                            ch,
                                            false,
                                            MimeTypes.APPLICATION_MPD,
                                            altHostMode,
                                            1,
                                            forceSoftwareDecoder
                                        )
                                        return
                                    }
                                    1 -> {
                                        playChannel(
                                            ch,
                                            false,
                                            MimeTypes.APPLICATION_M3U8,
                                            altHostMode,
                                            2,
                                            forceSoftwareDecoder
                                        )
                                        return
                                    }
                                }
                            }

                            if (
                                e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
                                !altHostMode
                            ) {
                                playChannel(ch, false, forcedMime, true, step, forceSoftwareDecoder)
                                return
                            }

                            val httpErr =
                                (e.cause as? HttpDataSource.InvalidResponseCodeException)?.let {
                                    "HTTP ${it.responseCode} (${it.dataSpec.uri.host})"
                                }
                            val detail = httpErr ?: "${e.errorCodeName}:${e.cause?.message ?: e.message}"
                            Toast.makeText(
                                this@MainActivity,
                                "Stream Error: $detail",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    })
                }

            updateDthBar(ch)
            if (closeGuide) setGuideVisible(false)
        } catch (e: Exception) {
            Toast.makeText(this, "Play Error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateDthBar(ch: Channel) {
        setTxt("tvDthChNo", effChNo(ch).padStart(3, '0'))
        setTxt("tvDthChName", ch.name)
        setTxt("tvDthGroup", ch.group)
        setTxt("tvDthClock", SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date()))
        (viewByName("ivDthLogo") as? ImageView)?.load(ch.logo) { crossfade(true) }

        val now = System.currentTimeMillis()
        val list = epgMap[ch.tvgId] ?: epgMap[ch.name] ?: emptyList()
        val idx = list.indexOfFirst { it.start <= now && it.stop > now }
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        if (idx != -1) {
            val cur = list[idx]
            
            val nxt = list.getOrNull(idx + 1)
            setTxt("tvDthNow", "NOW: ${cur.title}")
            setTxt("tvDthNowTime", "${fmt.format(Date(cur.start))} -${fmt.format(Date(cur.stop))}")
            val prog = (
                ((now - cur.start).toFloat() /
                    (cur.stop - cur.start).coerceAtLeast(1L)) * 100
                ).toInt().coerceIn(5, 100)
            (viewByName("pbDthProgress") as? ProgressBar)?.progress = prog
            setTxt("tvDthNext", "NEXT: ${nxt?.title ?: "Scheduled Program"}")
            setTxt(
                "tvDthNextTime",
                if (nxt != null) {
                    "${fmt.format(Date(nxt.start))} -${fmt.format(Date(nxt.stop))}"
                } else {
                    "--:-- - --:--"
                }
            )
        } else {
            setTxt("tvDthNow", "NOW: ${ch.name} Live")
            setTxt("tvDthNowTime", "--:-- - --:--")
            (viewByName("pbDthProgress") as? ProgressBar)?.progress = 45
            setTxt("tvDthNext", "NEXT: Upcoming Broadcast")
            setTxt("tvDthNextTime", "--:-- - --:--")
        }
        showDthBar()
    }

    private fun showDthBar() {
        dthInfoBar?.visibility = View.VISIBLE
        handler.removeCallbacks(hideDthRunnable)
        handler.postDelayed(hideDthRunnable, 6000)
    }

    private fun setGuideVisible(show: Boolean) {
        guideOverlay?.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            rvChannels?.requestFocus()
            handler.removeCallbacks(hideDthRunnable)
            dthInfoBar?.visibility = View.GONE
        }
    }

    private fun setupAdapters() {
        rvCategories?.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
                val tv = TextView(p.context).apply {
                    setPadding(28, 20, 20, 20)
                    textSize = 13f
                    isFocusable = true
                    layoutParams = ViewGroup.LayoutParams(-1, -2)
                }
                return object : RecyclerView.ViewHolder(tv) {}
            }

            override fun getItemCount() = categories.size

            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val c = categories[pos]
                (h.itemView as TextView).apply {
                    text = c
                    setTextColor(if (c == selectedCategory) -1 else 0xFF9CA3AF.toInt())
                    setBackgroundColor(if (c == selectedCategory) 0x33E52D27 else 0)
                    setOnClickListener {
                        selectedCategory = c
                        notifyDataSetChanged()
                        filterChannels()
                    }
                }
            }
        }
    }

    private fun filterChannels() {
        val q = etSearch?.text?.toString()?.trim()?.lowercase() ?: ""
        filteredChannels = allChannels
            .filter {
                (selectedCategory == "All" || it.group == selectedCategory) &&
                    (q.isEmpty() || it.name.lowercase().contains(q) || effChNo(it).contains(q))
            }
            .sortedBy { effChNo(it).toIntOrNull() ?: Int.MAX_VALUE }

        rvChannels?.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(p.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(20, 18, 20, 18)
                    isFocusable = true
                    isLongClickable = true
                    layoutParams = ViewGroup.LayoutParams(-1, -2)
                    addView(
                        TextView(p.context).apply {
                            id = android.R.id.text1
                            setBackgroundColor(0xFFE52D27.toInt())
                            setTextColor(-1)
                            setPadding(12, 4, 12, 4)
                            textSize = 11f
                        }
                    )
                    addView(
                        TextView(p.context).apply {
                            id = android.R.id.text2
                            setTextColor(-1)
                            setPadding(20, 0, 0, 0)
                            textSize = 14f
                        }
                    )
                }
                return object : RecyclerView.ViewHolder(row) {}
            }

            override fun getItemCount() = filteredChannels.size

            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val ch = filteredChannels[pos]
                h.itemView.findViewById<TextView>(android.R.id.text1).text = effChNo(ch)
                val nowProg = epgMap[ch.tvgId]?.firstOrNull {
                    it.start <= System.currentTimeMillis() && it.stop > System.currentTimeMillis()
                }?.title
                h.itemView.findViewById<TextView>(android.R.id.text2).text =
                    if (nowProg != null) "${ch.name}  •$nowProg" else ch.name
                h.itemView.setOnClickListener { playChannel(ch, true) }
                h.itemView.setOnLongClickListener {
                    showChMenu(ch)
                    true
                }
            }
        }
    }

    private fun showNumpadDialog() {
        val et = EditText(this).apply {
            hint =
 "Channel number"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("Jump to Channel")
            .setView(et)
            .setPositiveButton("Go") { _, _ ->
                allChannels.find { effChNo(it) == et.text.toString().trim() }
                    ?.let { playChannel(it, true) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onKeyDown(k: Int, e: KeyEvent?): Boolean {
        if (k in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            digitBuffer += (k - KeyEvent.KEYCODE_0)
            tvNumpadOsd?.text = digitBuffer
            tvNumpadOsd?.visibility = View.VISIBLE
            handler.removeCallbacks(commitDigitsRunnable)
            handler.postDelayed(commitDigitsRunnable, 1600)
            return true
        }
        if (k == KeyEvent.KEYCODE_BACK) {
            if (guideOverlay?.visibility == View.VISIBLE && currentChannel != null) {
                setGuideVisible(false)
                return true
            }
            if (guideOverlay?.visibility != View.VISIBLE) {
                setGuideVisible(true)
                return true
            }
        }
        if (
            (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) &&
            guideOverlay?.visibility != View.VISIBLE
        ) {
            if (dthInfoBar?.visibility == View.VISIBLE) setGuideVisible(true) else showDthBar()
            return true
        }
        return super.onKeyDown(k, e)
    }

    override fun onDestroy() {
        super.onDestroy()
        player?.release()
    }
}
