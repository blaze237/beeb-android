// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What probing one HLS master showed.
 * [confirmed]: playable as it is (its 1080p rendition loads, or it is itself a media playlist).
 * [no1080]: it loaded and lists no 1080p, so other CDNs of the same rendition need not be asked.
 * [fallback]: its best rendition, for when nothing is confirmed; [shaky] if its 1080p playlist failed to load.
 */
internal data class HdProbe(
    val confirmed: Boolean = false,
    val no1080: Boolean = false,
    val fallback: Variant? = null,
    val shaky: Boolean = false,
)

/**
 * The order in which HD masters are tried, and which one wins. Pure: time is passed in and nothing is fetched here.
 *
 * Preference is listing order, then master order within a listing. Work is done in that order too, but several tasks
 * may run at once. Other listings, and other CDNs of a rendition already being probed, are only asked when what is
 * running has finished without success or has taken longer than [HEDGE_MS].
 */
internal class HdPlan(private val listingCount: Int) {
    sealed class Task { internal var startedAt = -1L; internal var finished = false }
    class Listing(val index: Int) : Task()
    class Master(val listing: Int, val position: Int, val url: String) : Task() {
        /** The same path on another host, or with another token, is the same rendition. */
        val rendition = url.substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/')
        internal var probe: HdProbe? = null
    }
    /** The search is over; [url] is null when nothing playable was found. */
    class Outcome(val url: String?)

    private val listings = List(listingCount) { Listing(it) }
    private val masters = mutableListOf<Master>()
    private var widened = false
    private var confirmedAt = -1L
    private var lastFinish = 0L

    private fun running() = (listings + masters).filter { it.startedAt >= 0 && !it.finished }
    private fun overdue(task: Task, now: Long) = now - task.startedAt >= HEDGE_MS

    /** The next task to start now, or null if there is nothing (yet). The caller must start it. */
    fun next(now: Long): Task? {
        if (masters.any { it.probe?.confirmed == true }) return null
        val running = running()
        val task = masters.firstOrNull { m ->
            m.startedAt < 0 && !ruledOut(m) &&
                running.none { it is Master && it.rendition == m.rendition && !overdue(it, now) }
        } ?: run {
            if (listings.first().finished && running.isEmpty() || running.any { overdue(it, now) }) widened = true
            listings.firstOrNull { it.startedAt < 0 && (it.index == 0 || widened) }
        }
        task?.startedAt = now
        return task
    }
    private fun ruledOut(m: Master) = masters.any { it.probe?.no1080 == true && it.rendition == m.rendition }

    /** [urls] are the listing's masters in order; empty if it failed. */
    fun listed(listing: Listing, urls: List<String>, now: Long) {
        listing.finished = true; lastFinish = now
        urls.distinct().filter { url -> masters.none { it.url == url } }
            .mapIndexedTo(masters) { i, url -> Master(listing.index, i, url) }
        masters.sortWith(compareBy({ it.listing }, { it.position }))
    }
    fun probed(master: Master, probe: HdProbe, now: Long) {
        master.finished = true; master.probe = probe; lastFinish = now
        if (probe.confirmed && confirmedAt < 0) confirmedAt = now
    }

    /** Call when [next] has nothing to start. Null while it is worth waiting for running tasks. */
    fun outcome(now: Long): Outcome? {
        val running = running()
        val best = masters.firstOrNull { it.probe?.confirmed == true }
        if (best != null) {
            // Something preferred may be about to answer too: give it a moment, so the choice does not flip on jitter.
            val preferred = running.any { it is Listing && it.index < best.listing ||
                it is Master && masters.indexOf(it) < masters.indexOf(best) }
            return if (!preferred || now - confirmedAt >= GRACE_MS) Outcome(best.url) else null
        }
        if (running.isEmpty()) return Outcome(fallback())
        // Everything else has answered: do not let one stuck server hold up a playable stream.
        val stuck = listings.none { it.startedAt < 0 } && now - lastFinish >= STRAGGLER_MS
        return if (stuck) fallback()?.let(::Outcome) else null
    }
    private fun fallback(): String? = masters.mapNotNull { it.probe }.filter { it.fallback != null }
        .minWithOrNull(compareBy<HdProbe> { it.shaky }.thenByDescending { it.fallback!!.height }.thenByDescending { it.fallback!!.bandwidth })
        ?.fallback?.url

    companion object {
        const val HEDGE_MS = 1_500L
        const val GRACE_MS = 400L
        const val STRAGGLER_MS = 2_500L
    }
}

/**
 * Runs an [HdPlan] on at most [threads] threads, which are always shut down before returning.
 * [list] fetches the masters of a listing and [probe] checks one; either may throw. [onListing] is told, on the calling
 * thread and at most once, which listing is the most preferred one that loaded.
 */
internal class HdSearch(
    private val listingCount: Int,
    private val list: (Int) -> List<String>,
    private val probe: (String) -> HdProbe,
    private val onListing: (Int) -> Unit = {},
    private val threads: Int = 4,
) {
    /** The last failure seen, to explain a search that found nothing. */
    var lastError: Throwable? = null
        private set

    /** The master to play, or null. Throws InterruptedException if the caller is interrupted. */
    fun run(): String? {
        val plan = HdPlan(listingCount)
        val finished = LinkedBlockingQueue<() -> Unit>()
        val listed = arrayOfNulls<Boolean>(listingCount) // null: not back yet; false: failed
        var reported = false
        fun report(final: Boolean) {
            if (reported) return
            for (i in listed.indices) {
                if (listed[i] == null && !final) return
                if (listed[i] == true) { reported = true; onListing(i); return }
            }
        }
        val count = AtomicInteger()
        val pool = Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "beeb-hd-" + count.incrementAndGet()).apply { isDaemon = true }
        }
        var running = 0
        try {
            while (true) {
                val now = now()
                while (running < threads) {
                    val task = plan.next(now) ?: break
                    running++
                    pool.execute {
                        when (task) {
                            is HdPlan.Listing -> {
                                val urls = runCatching { list(task.index) }
                                finished.put {
                                    urls.onFailure { lastError = it }
                                    listed[task.index] = urls.isSuccess
                                    plan.listed(task, urls.getOrDefault(emptyList()), now())
                                    report(final = false)
                                }
                            }
                            is HdPlan.Master -> {
                                val result = runCatching { probe(task.url) }
                                finished.put {
                                    result.onFailure { lastError = it }
                                    plan.probed(task, result.getOrDefault(HdProbe()), now())
                                }
                            }
                        }
                    }
                }
                plan.outcome(now)?.let { report(final = true); return it.url }
                // Wakes at least every tick, because the plan's patience also runs out while nothing finishes.
                var event = finished.poll(TICK_MS, TimeUnit.MILLISECONDS)
                while (event != null) { running--; event(); event = finished.poll() }
            }
        } finally { pool.shutdownNow() }
    }
    private val began = System.nanoTime()
    private fun now() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
    private companion object { const val TICK_MS = 100L }
}
