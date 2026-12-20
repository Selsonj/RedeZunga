package com.example.protocol

/**
 * Bounded, time-limited duplicate detector for mesh packet IDs.
 */
class PacketDeduplicator(
    private val maxEntries: Int = 1024,
    private val ttlMs: Long = 10 * 60 * 1000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class Entry(val seenAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
    }

    /** Returns true when the packet ID is new, false when it is a duplicate. */
    @Synchronized
    fun markSeen(id: String): Boolean {
        val now = clock()
        prune(now)
        val existing = entries[id]
        if (existing != null && now - existing.seenAt <= ttlMs) return false
        entries[id] = Entry(now)
        return true
    }

    @Synchronized
    fun contains(id: String): Boolean {
        prune(clock())
        return entries.containsKey(id)
    }

    @Synchronized
    fun prune(now: Long = clock()) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.seenAt > ttlMs) iterator.remove()
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}
