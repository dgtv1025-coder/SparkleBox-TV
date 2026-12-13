package com.dgtv.sparkleboxtv

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity

data class TvChannel(
    val number: Int,
    val name: String,
    val streamUrl: String,
    val epgTitle: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var videoView: VideoView
    private lateinit var overlayBar: View
    private lateinit var tvChannelInfo: TextView
    private lateinit var tvEpgInfo: TextView
    private lateinit var btnPrevChannel: Button
    private lateinit var btnNextChannel: Button

    // Khali list — apni playlist setPlaylist(...) ke zariye daalein
    private var channels: MutableList<TvChannel> = mutableListOf()

    private var currentIndex = 0
    private val digitBuffer = StringBuilder()
    private val handler = Handler(Looper.getMainLooper())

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

        btnPrevChannel.setOnClickListener { previousChannel() }
        btnNextChannel.setOnClickListener { nextChannel() }

        videoView.setOnErrorListener { _, _, _ ->
            tvEpgInfo.text = "EPG / Stream: Stream load nahi ho saka — channel change karein"
            overlayBar.visibility = View.VISIBLE
            true
        }

        showEmptyPlaylistState()
        btnNextChannel.requestFocus()
    }

    fun setPlaylist(newChannels: List<TvChannel>) {
        channels = newChannels.toMutableList()
        if (channels.isNotEmpty()) {
            playChannelAt(0)
        } else {
            videoView.stopPlayback()
            showEmptyPlaylistState()
        }
    }

    private fun showEmptyPlaylistState() {
        tvChannelInfo.text = "Playlist khali hai — apni playlist add karein"
        tvEpgInfo.text = "EPG: Koi channel loaded nahi hai"
        overlayBar.visibility = View.VISIBLE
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
                handler.removeCallbacks(applyDigitRunnable)
                handler.postDelayed(applyDigitRunnable, 1200L)
                return true
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    nextChannel()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    previousChannel()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    overlayBar.visibility = if (overlayBar.visibility == View.VISIBLE) {
                        View.GONE
                    } else {
                        View.VISIBLE
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        handler.removeCallbacks(applyDigitRunnable)
        videoView.stopPlayback()
        super.onDestroy()
    }
}
