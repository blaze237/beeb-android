// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import java.util.concurrent.FutureTask

/**
 * Fetches optional captions on a background thread so they overlap stream
 * resolution instead of adding to time-to-first-frame. At most one job runs
 * per version; the first start() wins (so a listing supplied by hd() is reused).
 * result() never throws: caption failures must never abort playback.
 */
internal class CaptionPrefetch(private val fetch: (version: String, listingXml: String?) -> String) : AutoCloseable {
    private val jobs = HashMap<String, FutureTask<String>>()

    fun start(version: String, listingXml: String? = null) {
        synchronized(jobs) {
            if (version in jobs) return
            val job = FutureTask { fetch(version, listingXml) }
            jobs[version] = job
            Thread(job, "beeb-captions").apply { isDaemon = true }.start()
        }
    }

    fun result(version: String): String {
        start(version)
        val job = synchronized(jobs) { jobs.getValue(version) }
        return try { job.get() } catch (e: InterruptedException) { Thread.currentThread().interrupt(); "" } catch (e: Exception) { "" }
    }

    override fun close() { synchronized(jobs) { jobs.values.forEach { it.cancel(true) } } }
}
