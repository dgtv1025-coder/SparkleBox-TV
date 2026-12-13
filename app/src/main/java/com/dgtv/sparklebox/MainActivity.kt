package com.dgtv.sparklebox

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var videoView: VideoView
    private lateinit var overlayBar: View
    private lateinit var tvChannelInfo: TextView
    private lateinit var tvEpgInfo: TextView
    private lateinit var btnPrevChannel: Button
    private lateinit var btnNextChannel: Button
    private lateinit var btnPlaylistUrl: Button

    private val streamHelper = StreamHelper()
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var channels: MutableList<TvChannel> = mutableListOf()
    private var currentIndex = 0
    private val digitBuffer = StringBuilder()

    private val prefs by lazy {
        getSharedPreferences("sparklebox_prefs", Context.MODE_PRIVATE)
    }

    private val applyDigitRunnable = Runnable {
        val enteredNumber = digitBuffer.toString().toIntOrNull()
        digitBuffer.clear()
        if (enteredNumber != null) {
            selectChannelByNumber(enteredNumber)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        videoView = findViewById(R.id.videoView)
        overlayBar = findViewById(R.id.overlayBar)
        tvChannelInfo = findViewById(R.id.tvChannelInfo)
        tvEpgInfo = findViewById(R.id.tvEpgInfo)
        btnPrevChannel = findViewById(R.id.btnPrevChannel)
        btnNextChannel = findViewById(R.id.btnNextChannel)
        btnPlaylistUrl = findViewById(R.id.btnPlaylistUrl)

        btnPrevChannel.setOnClickListener { previousChannel() }
        btnNextChannel.setOnClickListener { nextChannel() }
        btnPlaylistUrl.setOnClickListener { showPlaylistUrlDialog() }

        videoView.setOnErrorListener { _, _, _ ->
            tvEpgInfo.text = "EPG / Stream: Stream play nahi ho saka — channel badlein"
            overlayBar.visibility = View.VISIBLE
            true
        }

        val savedUrl = prefs.getString("playlist_url", "").orEmpty()
        if (savedUrl.isNotBlank()) {
            loadPlaylistFromUrl(savedUrl)
        } else {
            showNoPlaylistState()
        }

        btnPlaylistUrl.requestFocus()
    }

    fun setPlaylist(newChannels: List<TvChannel>) {
        channels = newChannels.toMutableList()
        if (channels.isNotEmpty()) {
            playChannelAt(0)
        } else {
            videoView.stopPlayback()
            showNoPlaylistState()
        }
    }

    private fun showNoPlaylistState() {
        tvChannelInfo.text = "Playlist URL set nahi hai — 'Playlist URL' button dabayein"
        tvEpgInfo.text = "EPG: Koi channel loaded nahi hai"
        overlayBar.visibility = View.VISIBLE
    }

    private fun showPlaylistUrlDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://example.com/playlist.m3u"
            setText(prefs.getString("playlist_url", "").orEmpty())
            setSelection(text.length)
        }

        AlertDialog.Builder(this)
            .setTitle("Playlist URL")
            .setView(input)
            .setPositiveButton("Save & Load") { _, _ ->
                val url = input.text.toString().trim()
                prefs.edit().putString("playlist_url", url).apply()
                if (url.isNotEmpty()) {
                    loadPlaylistFromUrl(url)
                } else {
                    setPlaylist(emptyList())
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadPlaylistFromUrl(url: String) {
        tvChannelInfo.text = "Playlist load ho rahi hai..."
        tvEpgInfo.text = "EPG: Kripya pratiksha karein"
        overlayBar.visibility = View.VISIBLE

        ioExecutor.execute {
            val loaded = try {
                streamHelper.fetchM3uChannels(url)
            } catch (_: Exception) {
                emptyList()
            }

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (loaded.isNotEmpty()) {
                    setPlaylist(loaded)
                } else {
                    videoView.stopPlayback()
                    tvChannelInfo.text = "Playlist load nahi hui — URL check karein"
                    tvEpgInfo.text = "EPG: Koi channel nahi mila"
                    overlayBar.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun playChannelAt(index: Int) {
        if (channels.isEmpty()) return
        currentIndex = ((index % channels.size) + channels.size) % channels.size
        val channel = channels[currentIndex]

        tvChannelInfo.text = "CH ${channel.number} • ${channel.name}"
        tvEpgInfo.text = "EPG: ${channel.epgTitle}"
        overlayBar.visibility = View.VISIBLE

        if (channel.streamUrl.isNotBlank()) {
            videoView.stopPlayback()
            videoView.setVideoURI(Uri.parse(channel.streamUrl))
            videoView.start()
        }
    }

    private fun selectChannelByNumber(channelNumber: Int) {
        if (channels.isEmpty()) return
        val foundIndex = channels.indexOfFirst { it.number == channelNumber }
        if (foundIndex != -1) {
            playChannelAt(foundIndex)
        } else {
            tvEpgInfo.text = "EPG: Channel $channelNumber playlist mein nahi mila"
            overlayBar.visibility = View.VISIBLE
        }
    }

    private fun nextChannel() {
        if (channels.isNotEmpty()) {
            playChannelAt(currentIndex + 1)
        }
    }

    private fun previousChannel() {
        if (channels.isNotEmpty()) {
            playChannelAt(currentIndex - 1)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val digit = when (event.keyCode) {
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> '0'
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> '1'
                KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> '2'
                KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> '3'
                KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> '4'
                KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> '5'
                KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> '6'
                KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> '7'
                KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> '8'
                KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> '9'
                else -> null
            }

            if (digit != null) {
                digitBuffer.append(digit)
                tvChannelInfo.text = "Channel Number: $digitBuffer"
                overlayBar.visibility = View.VISIBLE
                mainHandler.removeCallbacks(applyDigitRunnable)
                mainHandler.postDelayed(applyDigitRunnable, 1200L)
                return true
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_CHANNEL_UP -> {
                    nextChannel()
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    previousChannel()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    showPlaylistUrlDialog()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(applyDigitRunnable)
        videoView.stopPlayback()
        ioExecutor.shutdown()
        super.onDestroy()
    }
}
