package com.dgtv.sparklebox

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

data class Channel(
    val chNo: String, val name: String, val group: String,
    val logo: String, val tvgId: String, val url: String,
    val clearKeyId: String? = null, val clearKeySecret: String? = null,
    val userAgent: String? = null, val referer: String? = null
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
        allChannels.find { it.chNo == target }?.let { playChannel(it, true) }
    }

    private val pickM3uLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            val text = contentResolver.openInputStream(it)?.bufferedReader()?.use { r -> r.readText() } ?: ""
            if (text.isNotEmpty()) {
                getSharedPreferences("sb_prefs", MODE_PRIVATE).edit().putString("m3u_raw", text).apply()
                loadParsedM3u(text)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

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
            if (guideOverlay.visibility == View.VISIBLE) setGuideVisible(false)
            else if (dthInfoBar.visibility == View.VISIBLE) setGuideVisible(true)
            else showDthBar()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { filterChannels() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        handler.post(object : Runnable {
            override fun run() {
                findViewById<TextView>(R.id.tvDthClock).text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                handler.postDelayed(this, 5000)
            }
        })

        val prefs = getSharedPreferences("sb_prefs", MODE_PRIVATE)
        val savedM3u = prefs.getString("m3u_raw", null)
        val savedEpgUrl = prefs.getString("epg_url", null)
        if (!savedM3u.isNullOrEmpty()) {
            loadParsedM3u(savedM3u)
            if (!savedEpgUrl.isNullOrEmpty()) fetchEpg(savedEpgUrl)
        } else showSetupDialog()
    }

    private fun setGuideVisible(visible: Boolean) {
        val params = playerView.layoutParams as FrameLayout.LayoutParams
        val d = resources.displayMetrics.density
        if (visible) {
            guideOverlay.visibility = View.VISIBLE
            touchControls.visibility = View.GONE
            dthInfoBar.visibility = View.GONE
            params.width = (210 * d).toInt()
            params.height = (118 * d).toInt()
            params.gravity = Gravity.TOP or Gravity.END
            params.setMargins(0, (8 * d).toInt(), (10 * d).toInt(), 0)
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
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 24, 40, 12) }
        val etM3u = EditText(this).apply { hint = "M3U URL"; setText(prefs.getString("m3u_url", "https://iptv-org.github.io/iptv/countries/in.m3u")) }
        val btnLocal = Button(this).apply { text = "Pick Local .m3u File"; setOnClickListener { pickM3uLauncher.launch("*/*") } }
        val etEpg = EditText(this).apply { hint = "XMLTV EPG URL (Optional)"; setText(prefs.getString("epg_url", "")) }
        layout.addView(etM3u); layout.addView(btnLocal); layout.addView(etEpg)

        AlertDialog.Builder(this).setTitle("Playlist & EPG").setView(layout)
            .setPositiveButton("Load") { _, _ ->
                val url = etM3u.text.toString().trim()
                val epg = etEpg.text.toString().trim()
                prefs.edit().putString("m3u_url", url).putString("epg_url", epg).apply()
                if (url.isNotEmpty()) fetchM3u(url)
                if (epg.isNotEmpty()) fetchEpg(epg)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun fetchM3u(url: String) {
        Toast.makeText(this, "Fetching M3U...", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
                val body = OkHttpClient().newCall(req).execute().body?.string() ?: ""
                handler.post {
                    if (body.contains("#EXTINF")) {
                        getSharedPreferences("sb_prefs", MODE_PRIVATE).edit().putString("m3u_raw", body).apply()
                        loadParsedM3u(body)
                    } else Toast.makeText(this, "Invalid M3U (0 CH)", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) { handler.post { Toast.makeText(this, "Error: ${e.message}", Toast.LENGTH_LONG).show() } }
        }
    }

    private fun loadParsedM3u(raw: String) {
        allChannels.clear()
        allChannels.addAll(StreamHelper.parseM3u(raw))
        tvChCount.text = "${allChannels.size} CH"
        categories = listOf("All") + allChannels.map { it.group }.distinct().sorted()
        selectedCategory = "All"
        setupAdapters()
        filterChannels()
        if (allChannels.isNotEmpty() && currentChannel == null) playChannel(allChannels[0], false)
    }

    private fun fetchEpg(url: String) {
        executor.execute {
            val parsed = StreamHelper.parseXmltv(url)
            if (parsed.isNotEmpty()) {
                handler.post {
                    epgMap.clear(); epgMap.putAll(parsed)
                    findViewById<TextView>(R.id.tvDthEpgSrc).text = "📅 XMLTV Loaded"
                    filterChannels()
                    currentChannel?.let { updateDthBar(it) }
                }
            }
        }
    }

    private fun playChannel(ch: Channel, closeGuide: Boolean) {
        currentChannel = ch
        player?.release()
        val headers = mutableMapOf("User-Agent" to (ch.userAgent ?: "Mozilla/5.0"))
        ch.referer?.let { headers["Referer"] = it }
        val httpFactory = OkHttpDataSource.Factory(OkHttpClient()).setDefaultRequestProperties(headers)
        val mediaFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
        StreamHelper.buildClearKeyDrm(ch)?.let { drm -> mediaFactory.setDrmSessionManagerProvider { drm } }

        player = ExoPlayer.Builder(this).setMediaSourceFactory(mediaFactory).build().also { exo ->
            playerView.player = exo
            exo.setMediaItem(MediaItem.fromUri(ch.url))
            exo.prepare(); exo.playWhenReady = true
            exo.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(v: VideoSize) {
                    if (v.width > 0) findViewById<TextView>(R.id.tvDthRes).text = "${v.width}X${v.height}P"
                }
            })
        }
        updateDthBar(ch)
        if (closeGuide) setGuideVisible(false)
    }

    private fun updateDthBar(ch: Channel) {
        findViewById<TextView>(R.id.tvDthChNum).text = ch.chNo
        findViewById<TextView>(R.id.tvDthChName).text = ch.name
        findViewById<ImageView>(R.id.ivDthLogo).load(ch.logo)
        StreamHelper.bindEpgViews(this, ch, epgMap)
    }

    private fun showDthBar() {
        dthInfoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideDthRunnable)
        handler.postDelayed(hideDthRunnable, 6000)
    }

    private fun setupAdapters() {
        rvCategories.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(p: ViewGroup, t: Int) = object : RecyclerView.ViewHolder(
                TextView(p.context).apply { setPadding(24, 20, 24, 20); textSize = 13f; isFocusable = true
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
        val q = etSearch.text.toString().trim().lowercase()
        filteredChannels = allChannels.filter {
            (selectedCategory == "All" || it.group == selectedCategory) &&
            (q.isEmpty() || it.name.lowercase().contains(q) || it.chNo.contains(q))
        }
        rvChannels.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(p.context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(20, 18, 20, 18); isFocusable = true
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
                row.addView(TextView(p.context).apply { id = android.R.id.text1; setBackgroundColor(0xFFE52D27.toInt()); setTextColor(0xFFFFFFFF.toInt()); setPadding(12, 4, 12, 4); textSize = 11f })
                row.addView(TextView(p.context).apply { id = android.R.id.text2; setTextColor(0xFFFFFFFF.toInt()); setPadding(20, 0, 0, 0); textSize = 14f })
                return object : RecyclerView.ViewHolder(row) {}
            }
            override fun getItemCount() = filteredChannels.size
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val ch = filteredChannels[pos]
                h.itemView.findViewById<TextView>(android.R.id.text1).text = ch.chNo
                val nowProg = epgMap[ch.tvgId]?.firstOrNull { it.start <= System.currentTimeMillis() && it.stop > System.currentTimeMillis() }?.title
                h.itemView.findViewById<TextView>(android.R.id.text2).text = if (nowProg != null) "${ch.name}  •  $nowProg" else ch.name
                h.itemView.setOnClickListener { playChannel(ch, true) }
            }
        }
    }

    private fun showNumpadDialog() {
        val et = EditText(this).apply { hint = "Channel number"; inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        AlertDialog.Builder(this).setTitle("Jump to Channel").setView(et)
            .setPositiveButton("Go") { _, _ -> allChannels.find { it.chNo == et.text.toString().trim() }?.let { playChannel(it, true) } }
            .setNegativeButton("Cancel", null).show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            digitBuffer += (keyCode - KeyEvent.KEYCODE_0).toString()
            tvNumpadOsd.text = digitBuffer; tvNumpadOsd.visibility = View.VISIBLE
            handler.removeCallbacks(commitDigitsRunnable); handler.postDelayed(commitDigitsRunnable, 1600)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (guideOverlay.visibility == View.VISIBLE && currentChannel != null) { setGuideVisible(false); return true }
            if (guideOverlay.visibility != View.VISIBLE) { setGuideVisible(true); return true }
        }
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) && guideOverlay.visibility != View.VISIBLE) {
            if (dthInfoBar.visibility == View.VISIBLE) setGuideVisible(true) else showDthBar()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() { super.onDestroy(); player?.release() }
}

