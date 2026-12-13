package com.dgtv.sparklebox

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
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
import androidx.media3.common.C
import androidx.media3.common.MediaItem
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
import coil.load
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.*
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
    val referer: String? = null
)

data class EpgProgram(val start: Long, val stop: Long, val title: String)

class MainActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var guideOverlay: LinearLayout
    private lateinit var touchControls: LinearLayout
    private lateinit var dthInfoBar: LinearLayout
    private lateinit var rvCategories: RecyclerView
    private lateinit var rvChannels: RecyclerView
    private lateinit var tvChCount: TextView
    private lateinit var tvNumpadOsd: TextView
    private lateinit var etSearch: EditText

    private var player: ExoPlayer? = null
    private val allChannels = mutableListOf<Channel>()
    private var filteredChannels = listOf<Channel>()
    private var categories = listOf("All")
    private var selectedCategory = "All"
    private var currentChannel: Channel? = null
    private val epgMap = mutableMapOf<String, MutableList<EpgProgram>>()

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var digitBuffer = ""

    private val hideDthRunnable = Runnable { dthInfoBar.visibility = View.GONE }
    private val commitDigitsRunnable = Runnable {
        tvNumpadOsd.visibility = View.GONE
        val target = digitBuffer
        digitBuffer = ""
        val found = allChannels.find { it.chNo == target }
        if (found != null) playChannel(found, closeGuide = true)
    }

    private val pickM3uLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            val text = contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() } ?: ""
            if (text.isNotEmpty()) {
                getSharedPreferences("sb_prefs", MODE_PRIVATE).edit().putString("m3u_raw", text).apply()
                parseM3u(text)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        hideSystemUI()

        playerView = findViewById(R.id.playerView)
        guideOverlay = findViewById(R.id.guideOverlay)
        touchControls = findViewById(R.id.touchControls)
        dthInfoBar = findViewById(R.id.dthInfoBar)
        rvCategories = findViewById(R.id.rvCategories)
        rvChannels = findViewById(R.id.rvChannels)
        tvChCount = findViewById(R.id.tvChCount)
        tvNumpadOsd = findViewById(R.id.tvNumpadOsd)
        etSearch = findViewById(R.id.etSearch)

        rvCategories.layoutManager = LinearLayoutManager(this)
        rvChannels.layoutManager = LinearLayoutManager(this)

        findViewById<Button>(R.id.btnSetup).setOnClickListener { showSetupDialog() }
        findViewById<Button>(R.id.btnFullscreen).setOnClickListener { setGuideVisible(false) }
        findViewById<Button>(R.id.btnOpenGuide).setOnClickListener { setGuideVisible(true) }
        findViewById<Button>(R.id.btnNumpad).setOnClickListener { showNumpadDialog() }

        playerView.setOnClickListener {
            if (guideOverlay.visibility == View.VISIBLE) {
                setGuideVisible(false)
            } else if (dthInfoBar.visibility == View.VISIBLE) {
                setGuideVisible(true)
            } else {
                showDthBar()
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { filterChannels() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        // Clock update loop
        handler.post(object : Runnable {
            override fun run() {
                val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                findViewById<TextView>(R.id.tvDthClock).text = timeStr
                handler.postDelayed(this, 5000)
            }
        })

        // Restore saved playlist & EPG
        val prefs = getSharedPreferences("sb_prefs", MODE_PRIVATE)
        val savedM3u = prefs.getString("m3u_raw", null)
        val savedEpgUrl = prefs.getString("epg_url", null)
        if (!savedM3u.isNullOrEmpty()) {
            parseM3u(savedM3u)
            if (!savedEpgUrl.isNullOrEmpty()) loadEpgFromUrl(savedEpgUrl)
        } else {
            showSetupDialog()
        }
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { ctrl ->
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun setGuideVisible(visible: Boolean) {
        val params = playerView.layoutParams as FrameLayout.LayoutParams
        if (visible) {
            guideOverlay.visibility = View.VISIBLE
            touchControls.visibility = View.GONE
            dthInfoBar.visibility = View.GONE
            val density = resources.displayMetrics.density
            params.width = (210 * density).toInt()
            params.height = (118 * density).toInt()
            params.gravity = Gravity.TOP or Gravity.END
            params.setMargins(0, (8 * density).toInt(), (10 * density).toInt(), 0)
        } else {
            guideOverlay.visibility = View.GONE
            touchControls.visibility = View.VISIBLE
            params.width = ViewGroup.LayoutParams.MATCH_PARENT
            params.height = ViewGroup.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.CENTER
            params.setMargins(0, 0, 0, 0)
            showDthBar()
        }
        playerView.layoutParams = params
    }

    private fun showSetupDialog() {
        val prefs = getSharedPreferences("sb_prefs", MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val etM3u = EditText(this).apply {
            hint = "M3U Playlist URL"
            setText(prefs.getString("m3u_url", "https://iptv-org.github.io/iptv/countries/in.m3u"))
        }
        val btnPickLocal = Button(this).apply {
            text = "Pick Local .m3u File"
            setOnClickListener { pickM3uLauncher.launch("*/*") }
        }
        val etEpg = EditText(this).apply {
            hint = "XMLTV EPG URL (Optional)"
            setText(prefs.getString("epg_url", ""))
        }
        layout.addView(etM3u)
        layout.addView(btnPickLocal)
        layout.addView(etEpg)

        AlertDialog.Builder(this)
            .setTitle("Playlist & EPG Source")
            .setView(layout)
            .setPositiveButton("Load") { _, _ ->
                val url = etM3u.text.toString().trim()
                val epg = etEpg.text.toString().trim()
                prefs.edit().putString("m3u_url", url).putString("epg_url", epg).apply()
                if (url.isNotEmpty()) loadM3uFromUrl(url)
                if (epg.isNotEmpty()) loadEpgFromUrl(epg)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadM3uFromUrl(url: String) {
        Toast.makeText(this, "Fetching M3U...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val client = OkHttpClient()
                val req = Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                    .build()
                val body = client.newCall(req).execute().body?.string() ?: ""
                handler.post {
                    if (body.contains("#EXTINF")) {
                        getSharedPreferences("sb_prefs", MODE_PRIVATE).edit().putString("m3u_raw", body).apply()
                        parseM3u(body)
                    } else {
                        Toast.makeText(this, "Invalid M3U response (0 CH)", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                handler.post { Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun parseM3u(raw: String) {
        val lines = raw.replace("\uFEFF", "").split(Regex("\\r\\n|\\r|\\n"))
        allChannels.clear()

        var title: String? = null
        var group = "Uncategorized"
        var logo = ""
        var tvgId = ""
        var chNo = ""
        var keyId: String? = null
        var keySecret: String? = null
        var ua: String? = null
        var ref: String? = null

        val grpRegex = Regex("""group-title="([^"]*)"""", RegexOption.IGNORE_CASE)
        val logoRegex = Regex("""tvg-logo="([^"]*)"""", RegexOption.IGNORE_CASE)
        val idRegex = Regex("""tvg-id="([^"]*)"""", RegexOption.IGNORE_CASE)
        val chnoRegex = Regex("""tvg-chno="([^"]*)"""", RegexOption.IGNORE_CASE)

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTINF:") -> {
                    val comma = line.lastIndexOf(',')
                    title = if (comma != -1) line.substring(comma + 1).trim() else "Channel ${allChannels.size + 1}"
                    group = grpRegex.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { "Uncategorized" } ?: "Uncategorized"
                    logo = logoRegex.find(line)?.groupValues?.get(1)?.trim() ?: ""
                    tvgId = idRegex.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { title!! } ?: title!!
                    chNo = chnoRegex.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { "${allChannels.size + 1}" } ?: "${allChannels.size + 1}"
                    keyId = null; keySecret = null; ua = null; ref = null
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=", ignoreCase = true) -> {
                    val keyPair = line.substringAfter("=").trim()
                    if (keyPair.contains(":")) {
                        keyId = keyPair.substringBefore(":").trim()
                        keySecret = keyPair.substringAfter(":").trim()
                    }
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true) -> {
                    ua = line.substringAfter("=").trim()
                }
                line.startsWith("#EXTVLCOPT:http-referrer=", ignoreCase = true) -> {
                    ref = line.substringAfter("=").trim()
                }
                !line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://")) -> {
                    if (title != null) {
                        val parts = line.split("|")
                        val streamUrl = parts[0].trim()
                        allChannels.add(Channel(chNo, title, group, logo, tvgId, streamUrl, keyId, keySecret, ua, ref))
                        title = null
                    }
                }
            }
        }

        tvChCount.text = "${allChannels.size} CH"
        val groups = allChannels.map { it.group }.distinct().sorted()
        categories = listOf("All") + groups
        selectedCategory = "All"
        setupCategoryAdapter()
        filterChannels()

        if (allChannels.isNotEmpty() && currentChannel == null) {
            playChannel(allChannels[0], closeGuide = false)
        }
    }

    private fun loadEpgFromUrl(url: String) {
        executor.execute {
            try {
                val xml = OkHttpClient().newCall(Request.Builder().url(url).build()).execute().body?.string() ?: return@execute
                val factory = XmlPullParserFactory.newInstance()
                val parser = factory.newPullParser()
                parser.setInput(StringReader(xml))

                val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
                var event = parser.eventType
                var curCh = ""; var curStart = 0L; var curStop = 0L; var curTitle = ""

                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "programme" -> {
                                curCh = parser.getAttributeValue(null, "channel") ?: ""
                                curStart = runCatching { fmt.parse(parser.getAttributeValue(null, "start"))?.time ?: 0L }.getOrDefault(0L)
                                curStop = runCatching { fmt.parse(parser.getAttributeValue(null, "stop"))?.time ?: 0L }.getOrDefault(0L)
                            }
                            "title" -> curTitle = parser.nextText()
                        }
                    } else if (event == XmlPullParser.END_TAG && parser.name == "programme" && curCh.isNotEmpty()) {
                        epgMap.getOrPut(curCh) { mutableListOf() }.add(EpgProgram(curStart, curStop, curTitle))
                    }
                    event = parser.next()
                }
                handler.post {
                    findViewById<TextView>(R.id.tvDthEpgSrc).text = "📅 XMLTV Loaded"
                    filterChannels()
                    currentChannel?.let { updateDthBar(it) }
                }
            } catch (_: Exception) {}
        }
    }

    @OptIn(UnstableApi::class)
    private fun playChannel(ch: Channel, closeGuide: Boolean) {
        currentChannel = ch
        player?.release()

        val headers = mutableMapOf<String, String>()
        headers["User-Agent"] = ch.userAgent ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
        ch.referer?.let { headers["Referer"] = it }

        val httpFactory = OkHttpDataSource.Factory(OkHttpClient()).setDefaultRequestProperties(headers)
        val mediaSourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)

        // Attach ClearKey DRM if #KODIPROP keyId:keySecret is present
        if (!ch.clearKeyId.isNullOrEmpty() && !ch.clearKeySecret.isNullOrEmpty()) {
            try {
                val kidB64 = hexToBase64Url(ch.clearKeyId)
                val keyB64 = hexToBase64Url(ch.clearKeySecret)
                val json = """{"keys":[{"kty":"oct","k":"$keyB64","kid":"$kidB64"}],"type":"temporary"}"""
                val drmCallback = LocalMediaDrmCallback(json.toByteArray())
                val drmManager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .build(drmCallback)
                mediaSourceFactory.setDrmSessionManagerProvider { drmManager }
            } catch (_: Exception) {}
        }

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build().also { exo ->
                playerView.player = exo
                exo.setMediaItem(MediaItem.fromUri(ch.url))
                exo.prepare()
                exo.playWhenReady = true
                exo.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            findViewById<TextView>(R.id.tvDthRes).text = "${videoSize.width}X${videoSize.height}P"
                        }
                    }
                })
            }

        updateDthBar(ch)
        if (closeGuide) setGuideVisible(false)
    }

    private fun hexToBase64Url(hex: String): String {
        val clean = hex.replace("-", "")
        val bytes = ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun updateDthBar(ch: Channel) {
        findViewById<TextView>(R.id.tvDthChNum).text = ch.chNo
        findViewById<TextView>(R.id.tvDthChName).text = ch.name
        findViewById<ImageView>(R.id.ivDthLogo).load(ch.logo)

        val now = System.currentTimeMillis()
        val list = epgMap[ch.tvgId] ?: epgMap[ch.name] ?: emptyList()
        val idx = list.indexOfFirst { it.start <= now && it.stop > now }
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())

        if (idx != -1) {
            val cur = list[idx]
            findViewById<TextView>(R.id.tvDthNow).text = "NOW: ${cur.title}"
            findViewById<TextView>(R.id.tvDthNowTime).text = "${fmt.format(Date(cur.start))} - ${fmt.format(Date(cur.stop))}"
            val pct = (((now - cur.start).toFloat() / (cur.stop - cur.start).coerceAtLeast(1L)) * 100).toInt().coerceIn(5, 100)
            findViewById<ProgressBar>(R.id.pbDthProgress).progress = pct

            val nxt = list.getOrNull(idx + 1)
            findViewById<TextView>(R.id.tvDthNext).text = "NEXT: ${nxt?.title ?: "Scheduled Program"}"
            findViewById<TextView>(R.id.tvDthNextTime).text = if (nxt != null) "${fmt.format(Date(nxt.start))} - ${fmt.format(Date(nxt.stop))}" else "--:-- - --:--"
        } else {
            findViewById<TextView>(R.id.tvDthNow).text = "NOW: ${ch.name} Live"
            findViewById<TextView>(R.id.tvDthNowTime).text = "--:-- - --:--"
            findViewById<ProgressBar>(R.id.pbDthProgress).progress = 45
            findViewById<TextView>(R.id.tvDthNext).text = "NEXT: Upcoming Broadcast"
            findViewById<TextView>(R.id.tvDthNextTime).text = "--:-- - --:--"
        }
    }

    private fun showDthBar() {
        dthInfoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideDthRunnable)
        handler.postDelayed(hideDthRunnable, 6000)
    }

    private fun setupCategoryAdapter() {
        rvCategories.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val tv = TextView(parent.context).apply {
                    setPadding(24, 20, 24, 20)
          
