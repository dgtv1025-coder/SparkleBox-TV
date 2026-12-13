package com.dgtv.sparklebox

import android.app.Activity
import android.util.Base64
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.*

object StreamHelper {

    fun parseM3u(raw: String): List<Channel> {
        val list = mutableListOf<Channel>()
        val lines = raw.replace("\uFEFF", "").split(Regex("\\r\\n|\\r|\\n"))
        var title: String? = null; var group = "Uncategorized"; var logo = ""; var tvgId = ""; var chNo = ""
        var keyId: String? = null; var keySecret: String? = null; var ua: String? = null; var ref: String? = null

        val grpRx = Regex("""group-title="([^"]*)"""", RegexOption.IGNORE_CASE)
        val logoRx = Regex("""tvg-logo="([^"]*)"""", RegexOption.IGNORE_CASE)
        val idRx = Regex("""tvg-id="([^"]*)"""", RegexOption.IGNORE_CASE)
        val noRx = Regex("""tvg-chno="([^"]*)"""", RegexOption.IGNORE_CASE)

        for (r in lines) {
            val line = r.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:") -> {
                    val comma = line.lastIndexOf(',')
                    title = if (comma != -1) line.substring(comma + 1).trim() else "Channel ${list.size + 1}"
                    group = grpRx.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { "Uncategorized" } ?: "Uncategorized"
                    logo = logoRx.find(line)?.groupValues?.get(1)?.trim() ?: ""
                    tvgId = idRx.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { title!! } ?: title!!
                    chNo = noRx.find(line)?.groupValues?.get(1)?.trim()?.ifEmpty { "${list.size + 1}" } ?: "${list.size + 1}"
                    keyId = null; keySecret = null; ua = null; ref = null
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=", true) -> {
                    val kp = line.substringAfter("=").trim()
                    if (kp.contains(":")) {
                        keyId = kp.substringBefore(":").trim()
                        keySecret = kp.substringAfter(":").trim()
                    } else if (kp.startsWith("{")) {
                        runCatching {
                            val kObj = JSONObject(kp).getJSONArray("keys").getJSONObject(0)
                            keyId = kObj.getString("kid")
                            keySecret = kObj.getString("k")
                        }
                    }
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=", true) -> ua = line.substringAfter("=").trim()
                line.startsWith("#EXTVLCOPT:http-referrer=", true) -> ref = line.substringAfter("=").trim()
                !line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://")) -> {
                    if (title != null) {
                        val pipeParts = line.split("|", limit = 2)
                        val cleanUrl = pipeParts[0].trim()
                        if (pipeParts.size > 1) {
                            pipeParts[1].split("&").forEach { param ->
                                val kv = param.split("=", limit = 2)
                                if (kv.size == 2) {
                                    val k = kv[0].trim().lowercase()
                                    val v = runCatching { URLDecoder.decode(kv[1].trim(), "UTF-8") }.getOrDefault(kv[1].trim())
                                    if (k == "user-agent") ua = v
                                    if (k == "referer" || k == "referrer") ref = v
                                }
                            }
                        }
                        list.add(Channel(chNo, title, group, logo, tvgId, cleanUrl, keyId, keySecret, ua ?: "VLC/3.0.18 LibVLC/3.0.18", ref))
                        title = null
                    }
                }
            }
        }
        return list
    }

    fun parseXmltv(url: String): Map<String, MutableList<EpgProgram>> {
        val map = mutableMapOf<String, MutableList<EpgProgram>>()
        try {
            val xml = OkHttpClient().newCall(Request.Builder().url(url).build()).execute().body?.string() ?: return map
            val parser = XmlPullParserFactory.newInstance().newPullParser().apply { setInput(StringReader(xml)) }
            val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
            var ev = parser.eventType; var ch = ""; var st = 0L; var sp = 0L; var ti = ""
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "programme" -> {
                            ch = parser.getAttributeValue(null, "channel") ?: ""
                            st = runCatching { fmt.parse(parser.getAttributeValue(null, "start"))?.time ?: 0L }.getOrDefault(0L)
                            sp = runCatching { fmt.parse(parser.getAttributeValue(null, "stop"))?.time ?: 0L }.getOrDefault(0L)
                        }
                        "title" -> ti = parser.nextText()
                    }
                } else if (ev == XmlPullParser.END_TAG && parser.name == "programme" && ch.isNotEmpty()) {
                    map.getOrPut(ch) { mutableListOf() }.add(EpgProgram(st, sp, ti))
                }
                ev = parser.next()
            }
        } catch (_: Exception) {}
        return map
    }

    @OptIn(UnstableApi::class)
    fun buildClearKeyDrm(ch: Channel): DefaultDrmSessionManager? {
        if (ch.clearKeyId.isNullOrEmpty() || ch.clearKeySecret.isNullOrEmpty()) return null
        return try {
            val kid = toBase64Url(ch.clearKeyId)
            val key = toBase64Url(ch.clearKeySecret)
            val json = """{"keys":[{"kty":"oct","k":"$key","kid":"$kid"}],"type":"temporary"}"""
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(LocalMediaDrmCallback(json.toByteArray()))
        } catch (_: Exception) { null }
    }

    private fun toBase64Url(input: String): String {
        val c = input.replace("-", "").trim()
        return if (c.length == 32 && c.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val bytes = ByteArray(16) { i -> c.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } else {
            input.replace("+", "-").replace("/", "_").replace("=", "")
        }
    }

    fun bindEpgViews(act: Activity, ch: Channel, epgMap: Map<String, List<EpgProgram>>) {
        val now = System.currentTimeMillis()
        val list = epgMap[ch.tvgId] ?: epgMap[ch.name] ?: emptyList()
        val idx = list.indexOfFirst { it.start <= now && it.stop > now }
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        if (idx != -1) {
            val cur = list[idx]; val nxt = list.getOrNull(idx + 1)
            act.findViewById<TextView>(R.id.tvDthNow).text = "NOW: ${cur.title}"
            act.findViewById<TextView>(R.id.tvDthNowTime).text = "${fmt.format(Date(cur.start))} - ${fmt.format(Date(cur.stop))}"
            act.findViewById<ProgressBar>(R.id.pbDthProgress).progress = (((now - cur.start).toFloat() / (cur.stop - cur.start).coerceAtLeast(1L)) * 100).toInt().coerceIn(5, 100)
            act.findViewById<TextView>(R.id.tvDthNext).text = "NEXT: ${nxt?.title ?: "Scheduled Program"}"
            act.findViewById<TextView>(R.id.tvDthNextTime).text = if (nxt != null) "${fmt.format(Date(nxt.start))} - ${fmt.format(Date(nxt.stop))}" else "--:-- - --:--"
        } else {
            act.findViewById<TextView>(R.id.tvDthNow).text = "NOW: ${ch.name} Live"
            act.findViewById<TextView>(R.id.tvDthNowTime).text = "--:-- - --:--"
            act.findViewById<ProgressBar>(R.id.pbDthProgress).progress = 45
            act.findViewById<TextView>(R.id.tvDthNext).text = "NEXT: Upcoming Broadcast"
            act.findViewById<TextView>(R.id.tvDthNextTime).text = "--:-- - --:--"
        }
    }
}
