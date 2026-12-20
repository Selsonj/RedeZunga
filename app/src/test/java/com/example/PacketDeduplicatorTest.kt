package com.example

import com.example.protocol.PacketDeduplicator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketDeduplicatorTest {

    @Test
    fun detectsDuplicatesAndExpiresAfterTtl() {
        var now = 0L
        val deduplicator = PacketDeduplicator(maxEntries = 100, ttlMs = 1_000L, clock = { now })
        assertTrue(deduplicator.markSeen("p1"))
        assertFalse(deduplicator.markSeen("p1"))
        now = 500L
        assertFalse(deduplicator.markSeen("p1"))
        now = 1_001L
        assertTrue(deduplicator.markSeen("p1"))
    }

    @Test
    fun boundsMemoryToMaxEntries() {
        val deduplicator = PacketDeduplicator(maxEntries = 3, ttlMs = 10_000L, clock = { 0L })
        assertTrue(deduplicator.markSeen("a"))
        assertTrue(deduplicator.markSeen("b"))
        assertTrue(deduplicator.markSeen("c"))
        assertTrue(deduplicator.markSeen("d"))
        assertFalse(deduplicator.contains("a"))
        assertTrue(deduplicator.contains("d"))
    }
}
