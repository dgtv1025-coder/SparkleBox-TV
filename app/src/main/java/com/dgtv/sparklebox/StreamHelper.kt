package com.dgtv.sparklebox

import java.net.HttpURLConnection
import java.net.URL

data class EpgProgram(
    val title: String = "",
    val channelId: String = "",
    val startTime: Long = 0L,
    val endTime: Long = 0L,
    val description: String = ""
)

data class TvChannel(
    val number: Int,
    val name: String,
    val streamUrl: String,
    val epgTitle: String
)

class StreamHelper {

    fun formatEpgText(program: EpgProgram?): String {
        if (program == null || program.title.isBlank()) {
            return "EPG: No program information available"
        }
        return "EPG: ${program.title}"
    }

    fun fetchM3uChannels(playlistUrl: String): List<TvChannel> {
        val cleanUrl = playlistUrl.trim()
        if (cleanUrl.isEmpty()) return emptyList()

        val connection = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 12000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SparkleBoxTV/1.0")
        }

        return try {
            val content = connection.inputStream.bufferedReader().use { it.readText() }
            parseM3u(content)
        } finally {
            connection.disconnect()
        }
    }

    fun parseM3u(m3uContent: String): List<TvChannel> {
        val channels = mutableListOf<TvChannel>()
        var currentName = ""
        var currentEpg = "Live Stream"
        var channelNumber = 1

        for (rawLine in m3uContent.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXTINF:")) {
                val titleFromLine = line.substringAfter(",", missingDelimiterValue = "").trim()
                val tvgName = Regex("""tvg-name="([^"]*)"""").find(line)?.groupValues?.get(1)?.trim()
                val groupTitle = Regex("""group-title="([^"]*)"""").find(line)?.groupValues?.get(1)?.trim()

                currentName = when {
                    titleFromLine.isNotEmpty() -> titleFromLine
                    !tvgName.isNullOrEmpty() -> tvgName
                    else -> "Channel $channelNumber"
                }

                currentEpg = when {
                    !tvgName.isNullOrEmpty() && !groupTitle.isNullOrEmpty() -> "$tvgName • $groupTitle"
                    !tvgName.isNullOrEmpty() -> tvgName
                    !groupTitle.isNullOrEmpty() -> "$currentName • $groupTitle"
                    else -> "$currentName • Live"
                }
            } else if (!line.startsWith("#")) {
                val finalName = if (currentName.isNotEmpty()) currentName else "Channel $channelNumber"
                channels.add(
                    TvChannel(
                        number = channelNumber,
                        name = finalName,
                        streamUrl = line,
                        epgTitle = currentEpg
                    )
                )
                channelNumber++
                currentName = ""
                currentEpg = "Live Stream"
            }
        }
        return channels
    }
}
