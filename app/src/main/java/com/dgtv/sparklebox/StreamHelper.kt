package com.dgtv.sparklebox

data class EpgProgram(
    val title: String = "",
    val channelId: String = "",
    val startTime: Long = 0L,
    val endTime: Long = 0L,
    val description: String = ""
)

class StreamHelper {

    fun formatEpgText(program: EpgProgram?): String {
        if (program == null || program.title.isBlank()) {
            return "EPG: Program info available nahi hai"
        }
        return "EPG: ${program.title}"
    }
}
