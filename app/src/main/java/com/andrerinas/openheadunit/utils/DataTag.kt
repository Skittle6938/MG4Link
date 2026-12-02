package com.andrerinas.openheadunit.utils

import android.net.TrafficStats

/**
 * The socket tag MG4Dash's 4G data window counts MG4Link's internet traffic by. MG4Link shares the
 * system uid 1000 with MG4Dash and the car's own apps, so Android can only tell its bytes apart by
 * a tag on its sockets. Only MG4Link's own internet calls carry it (update check and download,
 * ABRP live data), never the Android Auto link or anything local. A socket keeps the tag it was
 * opened with, pooled and reused ones included.
 */
object DataTag {
    /** Agreed with MG4Dash, which reads this tag; changing it means changing MG4Dash too. */
    const val INTERNET = 0x4D470009

    /** Tags the sockets this thread opens from now on; returns the previous tag for [restore]. */
    @JvmStatic
    fun set(): Int {
        val previous = TrafficStats.getThreadStatsTag()
        TrafficStats.setThreadStatsTag(INTERNET)
        return previous
    }

    /** Puts back the tag [set] returned, on the same thread. */
    @JvmStatic
    fun restore(previous: Int) {
        TrafficStats.setThreadStatsTag(previous)
    }

    /** Runs [block] with the sockets it opens tagged, the previous tag back afterwards. */
    inline fun <T> tagged(block: () -> T): T {
        val previous = set()
        try {
            return block()
        } finally {
            restore(previous)
        }
    }
}
