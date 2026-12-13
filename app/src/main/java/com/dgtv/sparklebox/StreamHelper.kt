package com.dgtv.sparklebox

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
        val lines = raw.lines()
        var name = ""; var group = "General"; var logo = ""; var tvgId = ""; var chNo = ""
        var keyId: String? = null; var keySec: String? = null
        var ua: String? = null; var ref: String? = null; var cookie: String? = null

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTINF:", true) -> {
                    name = line.substringAfterLast(",").trim().ifEmpty { "Channel ${list.size + 1}" }
                    group = attr(line, "group-title").ifEmpty { "General" }
                    logo = attr(line, "tvg-logo")
                    tvgId = attr(line, "tvg-id").ifEmpty { name }
                    chNo = attr(line, "tvg-chno").ifEmpty { attr(line, "channel-number") }.ifEmpty { "${list.size + 1}" }
                    attr(line, "user-agent").takeIf { it.isNotEmpty() }?.let { ua = it }
                    attr(line, "referer").takeIf { it.isNotEmpty() }?.let { ref = it }
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=", true) -> {
                    val v = line.substringAfter("=").trim()
                    if (v.startsWith("{")) {
                        runCatching {
                            val keys = JSONObject(v).getJSONArray("keys")
                            val pairs = mutableListOf<String>()
                            for (i in 0 until keys.length()) {
                                val k = keys.getJSONObject(i)
                                pairs.add("${k.getString("kid")}:${k.getString("k")}")
                            }
                            keyId = pairs.joinToString(","); keySec = "MULTI"
                        }
                    } else if (v.contains(":")) {
                        keyId = v; keySec = "MULTI"
                    }
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.stream_headers=", true) -> {
                    parseParams(line.substringAfter("=")).forEach { (k, v) ->
                        when (k) {
                            "cookie" -> cookie = v
                            "user-agent" -> ua = v
                            "referer", "referrer" -> ref = v
                        }
                    }
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=", true) -> ua = line.substringAfter("=").trim()
                line.startsWith("#EXTVLCOPT:http-referrer=", true) -> ref = line.substringAfter("=").trim()
                line.startsWith("#EXTHTTP:", true) -> {
                    runCatching {
                        val j = JSONObject(line.substringAfter(":").trim())
                        j.keys().forEach { k ->
                            when (k.lowercase()) {
                                "cookie" -> cookie = j.getString(k)
                                "user-agent" -> ua = j.getString(k)
                                "referer", "referrer" -> ref = j.getString(k)
                            }
                        }
                    }
                }
                !line.startsWith("#") -> {
                    val decoded = runCatching { if (line.contains("%7C", true)) URLDecoder.decode(line, "UTF-8") else line }.getOrDefault(line)
                    val cleanUrl = decoded.substringBefore("|").trim()
                    val pipePart = decoded.substringAfter("|", "")
                    if (pipePart.isNotEmpty()) {
                        parseParams(pipePart).forEach { (k, v) ->
                            when (k) {
                                "cookie" -> if (cookie.isNullOrEmpty()) cookie = v
                                "user-agent" -> if (ua.isNullOrEmpty()) ua = v
                                "referer", "referrer" -> if (ref.isNullOrEmpty()) ref = v
                            }
                        }
                    }
                    if (cleanUrl.startsWith("http", true)) {
                        list.add(Channel(chNo, name, group, logo, tvgId, cleanUrl, keyId, keySec, ua, ref, cookie))
                    }
                    name = ""; group = "General"; logo = ""; tvgId = ""; chNo = ""
                    keyId = null; keySec = null; ua = null; ref = null; cookie = null
                }
            }
        }
        return list
    }

    private fun parseParams(raw: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        raw.split("&").forEach { part ->
            val idx = part.indexOf("=")
            if (idx > 0) {
                val k = part.substring(0, idx).trim().lowercase()
                val v = part.substring(idx + 1).trim()
                map[k] = v
            }
        }
        return map
    }

    private fun attr(line: String, key: String): String {
        val m = Regex("""$key="([^"]*)"""", RegexOption.IGNORE_CASE).find(line)
        return m?.groupValues?.getOrNull(1)?.trim() ?: ""
    }

    fun parseXmltv(url: String): Map<String, List<EpgProgram>> {
        val map = mutableMapOf<String, MutableList<EpgProgram>>()
        try {
            val req = Request.Builder().url(url).header("User-Agent", "SparkleTV/2.0").build()
            val xml = OkHttpClient().newCall(req).execute().body?.string() ?: return emptyMap()
            val parser = XmlPullParserFactory.newInstance().newPullParser().apply { setInput(StringReader(xml)) }
            val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
            var event = parser.eventType
            var ch = ""; var start = 0L; var stop = 0L; var title = ""
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "programme" -> {
                            ch = parser.getAttributeValue(null, "channel") ?: ""
                            start = runCatching { fmt.parse(parser.getAttributeValue(null, "start") ?: "")?.time ?: 0L }.getOrDefault(0L)
                            stop = runCatching { fmt.parse(parser.getAttributeValue(null, "stop") ?: "")?.time ?: 0L }.getOrDefault(0L)
                        }
                        "title" -> title = runCatching { parser.nextText() }.getOrDefault("")
                    }
                } else if (event == XmlPullParser.END_TAG && parser.name == "programme" && ch.isNotEmpty() && title.isNotEmpty()) {
                    map.getOrPut(ch) { mutableListOf() }.add(EpgProgram(start, stop, title))
                    ch = ""; title = ""
                }
                event = parser.next()
            }
        } catch (_: Exception) {}
        return map
    }
}
