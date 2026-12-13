package com.dgtv.sparklebox

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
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
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.util.Base64
import coil.load
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class Channel(
    val chNo: String, val name: String, val group: String, val logo: String,
    val tvgId: String, val url: String, val clearKeyId: String? = null,
    val clearKeySecret: String? = null, val userAgent: String? = null,
    val referer: String? = null, val cookie: String? = null
)

data class EpgProgram(val start: Long, val stop: Long, val title: String)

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
    private var digitBuffer = ""
    private val hideDthRunnable = Runnable { dthInfoBar?.visibility = View.GONE }
    private val commitDigitsRunnable = Runnable {
        val target = digitBuffer.trimStart('0').ifEmpty { "0" }
        digitBuffer = ""
        tvNumpadOsd?.visibility = View.GONE
        allChannels.find { getEffectiveChNo(it) == target || getEffectiveChNo(it).padStart(3, '0') == target.padStart(3, '0') }?.let {
            playChannel(it, true)
        } ?: Toast.makeText(this, "Channel $target not found", Toast.LENGTH_SHORT).show()
    }

    private fun <T : View> findView(idName: String): T? {
        val resId = resources.getIdentifier(idName, "id", packageName)
        return if (resId != 0) findViewById(resId) else null
    }

    private fun safeText(idName: String, value: String) {
        findView<TextView>(idName)?.text = value
    }

    private fun getCustomChMap(): MutableMap<String, String> {
        val raw = getSharedPreferences("sb_prefs", MODE_PRIVATE).getString("custom_ch_nos", "{}") ?: "{}"
        val map = mutableMapOf<String, String>()
        runCatching {
            val obj = JSONObject(raw)
            obj.keys().forEach { k -> map[k] = obj.getString(k) }
        }
        return map
    }

    private fun saveCustomChNo(ch: Channel, newNo: String?) {
        val map = getCustomChMap()
        val key = "${ch.name}|${ch.url}"
        if (newNo.isNullOrBlank()) map.remove(key) else map[key] = newNo.trim()
        getSharedPreferences("sb_prefs", MODE_PRIVATE).edit()
            .putString("custom_ch_nos", JSONObject(map as Map<*, *>).toString())
            .apply()
    }

    private fun getEffectiveChNo(ch: Channel): String {
        val map = getCustomChMap()
        return map["${ch.name}|${ch.url}"] ?: ch.chNo
    }

    private fun showChannelOptionsMenu(ch: Channel) {
        val hasCustom = getCustomChMap().containsKey("${ch.name}|${ch.url}")
        val options = if (hasCustom) {
            arrayOf("Change Channel Number", "Reset Channel Number (${ch.chNo})")
        } else {
            arrayOf("Change Channel Number")
        }
        AlertDialog.Builder(this)
            .setTitle(ch.name)
            .setItems(options) { _, which ->
                if (which == 0) {
                    promptNewChannelNumber(ch)
                } else {
                    saveCustomChNo(ch, null)
                    filterChannels()
                    if (currentChannel?.url == ch.url) updateDthBar(ch)
                    Toast.makeText(this, "Reset to CH ${ch.chNo}", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun promptNewChannelNumber(ch: Channel) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val et = EditText(this).apply {
            hint = "New channel number"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(getEffectiveChNo(ch))
            setSelection(text.length)
        }
        container.addView(et)

        AlertDialog.Builder(this)
            .setTitle("Change Channel Number")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val entered = et.text.toString().trim()
                if (entered.isNotEmpty()) {
                    saveCustomChNo(ch, entered)
                    filterChannels()
                    if (currentChannel?.url == ch.url) updateDthBar(ch)
                    Toast.makeText(this, "${ch.name} → CH $entered", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private val pickM3uFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            runCatching {
                val text = contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() } ?: ""
                if (text.contains("#EXTINF")) {
                    getSharedPreferences("sb_prefs", MODE_PRIVATE).edit().putString("cached_m3u", text).apply()
                    loadParsedM3u(text)
                } else Toast.makeText(this, "Invalid M3U File", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layoutId = resources.getIdentifier("activity_main", "layout", packageName)
        if (layoutId != 0) setContentView(layoutId)
        hideSystemBars()

        playerView = findView("playerView")
        playerView?.useController = false
        dthInfoBar = findView("dthInfoBar")
        guideOverlay = findView("guideOverlay")
        rvCategories = findView("rvCategories")
        rvChannels = findView("rvChannels")
        etSearch = findView("etSearch")
        tvNumpadOsd = findView("tvNumpadOsd")
        tvChCount = findView("tvChCount")

        rvCategories?.layoutManager = LinearLayoutManager(this)
        rvChannels?.layoutManager = LinearLayoutManager(this)

        findView<View>("btnPlaylistSetup")?.setOnClickListener { showSetupDialog() }
        findView<View>("btnNumpadTrigger")?.setOnClickListener { showNumpadDialog() }
        findView<View>("btnCloseGuide")?.setOnClickListener { setGuideVisible(false) }

        playerView?.setOnClickListener {
            if (guideOverlay?.visibility == View.VISIBLE) setGuideVisible(false)
            else if (dthInfoBar?.visibility == View.VISIBLE) setGuideVisible(true)
            else showDthBar()
        }

        etSearch?.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { filterChannels() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        setupAdapters()
        loadSavedOrPrompt()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun loadSavedOrPrompt() {
        val prefs = getSharedPreferences("sb_prefs", MODE_PRIVATE)
        val cached = prefs.getString("cached_m3u", null)
        val m3uUrl = prefs.getString("m3u_url", null)
        val epgUrl = prefs.getString("epg_url", null)
        if (!cached.isNullOrEmpty()) loadParsedM3u(cached)
        if (!m3uUrl.isNullOrEmpty()) fetchM3u(m3uUrl) else if (cached.isNullOrEmpty()) showSetupDialog()
        if (!epgUrl.isNullOrEmpty()) fetchEpg(epgUrl)
    }

    private fun showSetupDialog() {
        val prefs = getSharedPreferences("sb_prefs", MODE_PRIVATE)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 12) }
        val etM3u = EditText(this).apply { hint = "M3U URL"; setText(prefs.getString("m3u_url", "https://iptv-org.github.io/iptv/countries/in.m3u")) }
        val btnLocal = Button(this).apply { text = "Pick Local .m3u File"; setOnClickListener { pickM3uFile.launch("*/*") } }
        val etEpg = EditText(this).apply { hint = "XMLTV EPG URL (Optional)"; setText(prefs.getString("epg_url", "")) }
        layout.addView(etM3u); layout.addView(btnLocal); layout.addView(etEpg)

        AlertDialog.Builder(this).setTitle("Playlist & EPG").setView(layout)
            .setPositiveButton("Load") { _, _ ->
                val url = etM3u.text.toString().trim()
                val epg = etEpg.text.toString().trim()
                prefs.edit().putString("m3u_url", url).putString("epg_url", epg).apply()
                fetchM3u(url)
                fetchEpg(epg)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun fetchM3u(url: String) {
        if (url.isEmpty()) return
        Toast.makeText(this, "Syncing Channels...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "plaYtv/7.1.3 (Linux;Android 13) ExoPlayerLib/2.11.7").build()
                val body = OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build().newCall(req).execute().body?.string() ?: ""
                handler.post {
                    if (body.contains("#EXTINF")) {
                        getSharedPreferences("sb_prefs", MODE_PRIVATE).edit().putString("cached_m3u", body).apply()
                        loadParsedM3u(body)
                    } else Toast.makeText(this, "Invalid M3U (0 CH)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) { handler.post { Toast.makeText(this, "M3U Error: ${e.message}", Toast.LENGTH_SHORT).show() } }
        }
    }

    private fun loadParsedM3u(raw: String) {
        allChannels.clear()
        allChannels.addAll(StreamHelper.parseM3u(raw))
        tvChCount?.text = "${allChannels.size} CH"
        categories = listOf("All") + allChannels.map { it.group }.distinct()
        selectedCategory = "All"
        rvCategories?.adapter?.notifyDataSetChanged()
        filterChannels()
        if (allChannels.isNotEmpty() && currentChannel == null) playChannel(allChannels[0], false)
    }

    private fun fetchEpg(url: String) {
        if (url.isEmpty()) return
        executor.execute {
            val parsed = StreamHelper.parseXmltv(url)
            if (parsed.isNotEmpty()) {
                handler.post {
                    epgMap.clear(); epgMap.putAll(parsed)
                    findView<View>("tvEpgBadge")?.visibility = View.VISIBLE
                    filterChannels()
                    currentChannel?.let { updateDthBar(it) }
                }
            }
        }
    }

    private fun toB64Url(hex: String): String {
        val c = hex.replace("-", "").trim()
        return if (c.length == 32 && c.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val bytes = ByteArray(16) { i -> c.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } else {
            hex.replace("+", "-").replace("/", "_").replace("=", "")
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildMultiClearKey(ch: Channel): DefaultDrmSessionManager? {
        if (ch.clearKeyId.isNullOrEmpty()) return null
        return try {
            val keysArr = JSONArray()
            if (ch.clearKeySecret == "MULTI" || ch.clearKeyId.contains(":")) {
                ch.clearKeyId.split(",").forEach { pair ->
                    val parts = pair.trim().split(":")
                    if (parts.size == 2) {
                        keysArr.put(JSONObject().put("kty", "oct").put("k", toB64Url(parts[1])).put("kid", toB64Url(parts[0])))
                    }
                }
            } else if (!ch.clearKeySecret.isNullOrEmpty()) {
                keysArr.put(JSONObject().put("kty", "oct").put("k", toB64Url(ch.clearKeySecret)).put("kid", toB64Url(ch.clearKeyId)))
            }
            if (keysArr.length() == 0) return null
            val json = JSONObject().put("keys", keysArr).put("type", "temporary").toString()
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(true)
                .build(LocalMediaDrmCallback(json.toByteArray()))
        } catch (_: Exception) { null }
    }

    @OptIn(UnstableApi::class)
    private fun playChannel(ch: Channel, closeGuide: Boolean) {
        currentChannel = ch
        player?.release()
        val ua = ch.userAgent ?: "plaYtv/7.1.3 (Linux;Android 13) ExoPlayerLib/2.11.7"
        val okClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val b = chain.request().newBuilder().header("User-Agent", ua)
                ch.referer?.let { b.header("Referer", it) }
                ch.cookie?.let { b.header("Cookie", it) }
                chain.proceed(b.build())
            }
            .build()

        val httpFactory = OkHttpDataSource.Factory(okClient)
        val mediaFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
        buildMultiClearKey(ch)?.let { drm -> mediaFactory.setDrmSessionManagerProvider { drm } }

        val mediaBuilder = MediaItem.Builder().setUri(ch.url)
        if (ch.url.contains(".mpd", ignoreCase = true)) {
            mediaBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
        } else if (ch.url.contains(".m3u8", ignoreCase = true)) {
            mediaBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }

        player = ExoPlayer.Builder(this).setMediaSourceFactory(mediaFactory).build().also { exo ->
            playerView?.player = exo
            exo.setMediaItem(mediaBuilder.build())
            exo.prepare(); exo.playWhenReady = true
            exo.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(v: VideoSize) {
                    if (v.width > 0) safeText("tvDthRes", "${v.width}X${v.height}P")
                }
                override fun onPlayerError(error: PlaybackException) {
                    Toast.makeText(this@MainActivity, "Stream Error: ${error.errorCodeName} - ${error.cause?.message ?: error.message}", Toast.LENGTH_LONG).show()
                }
            })
        }
        updateDthBar(ch)
        if (closeGuide) setGuideVisible(false)
    }

    private fun updateDthBar(ch: Channel) {
        val displayNo = getEffectiveChNo(ch)
        safeText("tvDthChNo", displayNo.padStart(3, '0'))
        safeText("tvDthChName", ch.name)
        safeText("tvDthGroup", ch.group)
        safeText("tvDthClock", SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date()))
        findView<ImageView>("ivDthLogo")?.load(ch.logo) { crossfade(true) }
        runCatching { StreamHelper.bindEpgViews(this, ch, epgMap) }
        showDthBar()
    }

    private fun showDthBar() {
        dthInfoBar?.visibility = View.VISIBLE
        handler.removeCallbacks(hideDthRunnable)
        handler.postDelayed(hideDthRunnable, 6000)
    }

    private fun setGuideVisible(show: Boolean) {
        guideOverlay?.visibility = if (show) View.VISIBLE else View.GONE
        if (show) { rvChannels?.requestFocus(); handler.removeCallbacks(hideDthRunnable); dthInfoBar?.visibility = View.GONE }
    }

    private fun setupAdapters() {
        rvCategories?.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(p: ViewGroup, t: Int) = object : RecyclerView.ViewHolder(
                TextView(p.context).apply { setPadding(28, 20, 20, 20); textSize = 13f; isFocusable = true
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
            ) {}
            override fun getItemCount() = categories.size
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val cat = categories[pos]; val tv = h.itemView as TextView; tv.text = cat
                tv.setTextColor(if (cat == selectedCategory) 0xFFFFFFFF.toInt() else 0xFF9CA3AF.toInt())
                tv.setBackgroundColor(if (cat == selectedCategory) 0x33E52D27 else 0x00000000)
                tv.setOnClickListener { selectedCategory = cat; notifyDataSetChanged(); filterChannels() }
            }
        }
    }

    private fun filterChannels() {
        val q = etSearch?.text?.toString()?.trim()?.lowercase() ?: ""
        filteredChannels = allChannels.filter {
            val effNo = getEffectiveChNo(it)
            (selectedCategory == "All" || it.group == selectedCategory) &&
            (q.isEmpty() || it.name.lowercase().contains(q) || effNo.contains(q))
        }.sortedBy { getEffectiveChNo(it).toIntOrNull() ?: Int.MAX_VALUE }

        rvChannels?.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(p.context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(20, 18, 20, 18); isFocusable = true; isLongClickable = true
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
                row.addView(TextView(p.context).apply { id = android.R.id.text1; setBackgroundColor(0xFFE52D27.toInt()); setTextColor(0xFFFFFFFF.toInt()); setPadding(12, 4, 12, 4); t
