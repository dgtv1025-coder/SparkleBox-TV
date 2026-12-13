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
            return "EPG: Program info available nahi hai"
        }
        return "EPG: ${program.title}"
    }

    fun fetchM3uChannels(playlistUrl: String): List<TvChannel> {
        val trimmedUrl = playlistUrl.trim()
        if (trimmedUrl.isEmpty()) return emptyList()

        val connection = (URL(trimmedUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
        }

        return try {
            val rawText = connection.inputStream.bufferedReader().use { it.readText() }
            parseM3u(rawText)
        } finally {
            connection.disconnect()
        }
    }

    fun parseM3u(m3uContent: String): List<TvChannel> {
        val result = mutableListOf<TvChannel>()
        var currentName = ""
        var currentEpg = "Live Broadcast"
        var channelNum = 1

        for (rawLine in m3uContent.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXTINF:")) {
                val titlePart = line.substringAfter(",", missingDelimiterValue = "").trim()
                currentName = if (titlePart.isNotEmpty()) titlePart else "Channel $channelNum"

                val tvgNameMatch = Regex("""tvg-name="([^"]*)"""").find(line)?.groupValues?.get(1)?.trim()
                val groupMatch = Regex("""group-title="([^"]*)"""").find(line)?.groupValues?.get(1)?.trim()
                currentEpg = when {
                    !groupMatch.isNullOrEmpty() && !tvgNameMatch.isNullOrEmpty() -> "$tvgNameMatch • $groupMatch"
                    !tvgNameMatch.isNullOrEmpty() -> tvgNameMatch
                    !groupMatch.isNullOrEmpty() -> groupMatch
                    else -> "$currentName • Live"
                }
            } else if (!line.startsWith("#")) {
                val nameToUse = if (currentName.isNotEmpty()) currentName else "Channel $channelNum"
                result.add(
                    TvChannel(
                        number = channelNum,
                        name = nameToUse,
                        streamUrl = line,
                        epgTitle = currentEpg
                    )
                )
                channelNum++
                currentName = ""
                currentEpg = "Live Broadcast"
            }
        }
        return result
    }
}
