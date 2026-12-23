// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Fetches optional captions on a background thread so they overlap stream
 * resolution instead of adding to time-to-first-frame. At most one job runs
 * per version; the first start() wins (so a listing supplied by hd() is reused).
 * result() never throws and waits at most [waitMs]: captions must never abort playback or hold it up for long.
 */
internal class CaptionPrefetch(
    private val waitMs: Long = 3_000,
    private val fetch: (version: String, listingXml: String?) -> String,
) : AutoCloseable {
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
        return try { job.get(waitMs, TimeUnit.MILLISECONDS) }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); "" }
        catch (e: TimeoutException) { job.cancel(true); "" }
        catch (e: Exception) { "" }
    }

    override fun close() { synchronized(jobs) { jobs.values.forEach { it.cancel(true) } } }
}
