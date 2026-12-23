// SPDX-License-Identifier: GPL-3.0-or-later
package org.beebplayer.android

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Orders background writes against immediate ones: a queued write that has been superseded by any later write is
 * dropped, so an older background save can never replace a newer immediate one.
 */
internal class OrderedWriter(private val background: Executor) {
    private val latest = AtomicLong()
    private val lock = Any()
    /** Runs [write] on the background executor unless a newer write arrives first. */
    fun later(write: () -> Unit) {
        val ticket = latest.incrementAndGet()
        background.execute { synchronized(lock) { if (latest.get() == ticket) write() } }
    }
    /** Runs [write] on this thread before returning, waiting for at most the one write already in progress. */
    fun now(write: () -> Unit) {
        latest.incrementAndGet()
        synchronized(lock) { write() }
    }
}
