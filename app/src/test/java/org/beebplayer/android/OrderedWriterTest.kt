package org.beebplayer.android

import org.junit.Assert.*
import org.junit.Test

class OrderedWriterTest {
    private val queue = mutableListOf<Runnable>()
    private val writer = OrderedWriter { queue += it }
    private val written = mutableListOf<String>()

    @Test fun immediateWriteIsNeverReplacedByAnOlderQueuedOne() {
        writer.later { written += "periodic" }
        writer.now { written += "final" }
        assertEquals(listOf("final"), written)
        queue.forEach(Runnable::run)
        assertEquals(listOf("final"), written)
    }

    @Test fun onlyTheNewestQueuedWriteRuns() {
        writer.later { written += "first" }
        writer.later { written += "second" }
        queue.forEach(Runnable::run)
        assertEquals(listOf("second"), written)
    }
}
