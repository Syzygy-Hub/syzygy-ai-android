package com.syzygy.ai.memory

import com.syzygy.ai.contracts.memory.MemoryEntry
import com.syzygy.ai.contracts.memory.NamespacedMemoryManager

private val WORD = Regex("""[\p{L}\p{M}\p{N}]+""")

/** The different words of [text]: lower-cased runs of letters, combining marks and digits. */
internal fun words(text: String): Set<String> = WORD.findAll(text.lowercase()).map { it.value }.toSet()

/**
 * A [NamespacedMemoryManager] that keeps entries in memory only. Safe to call from several threads.
 *
 * The [com.syzygy.ai.contracts.memory.MemoryManager] functions use the namespace `default`. An entry
 * whose id is already in the namespace replaces it.
 *
 * Retrieval scores an entry by how many different words of the query it has; entries with none are
 * left out. Highest score comes first, then the newest timestamp, then the latest added. A query
 * without words returns the newest first, and a limit of 0 or less returns nothing.
 */
class InMemoryMemoryManager : NamespacedMemoryManager {
    private val lock = Any()

    /** Entries of each namespace, by id, in the order added. */
    private val namespaces = HashMap<String, LinkedHashMap<String, MemoryEntry>>()

    override suspend fun add(entry: MemoryEntry) = addToNamespace(entry, DEFAULT_NAMESPACE)

    override suspend fun retrieve(
        query: String,
        limit: Int,
    ): List<MemoryEntry> = retrieveFromNamespace(query, DEFAULT_NAMESPACE, limit)

    /** Clears the namespace `default`. */
    override suspend fun clear() = clearNamespace(DEFAULT_NAMESPACE)

    override suspend fun addToNamespace(
        entry: MemoryEntry,
        namespace: String,
    ) {
        synchronized(lock) {
            val entries = namespaces.getOrPut(namespace) { LinkedHashMap() }
            entries.remove(entry.id)
            entries[entry.id] = entry
        }
    }

    override suspend fun retrieveFromNamespace(
        query: String,
        namespace: String,
        limit: Int?,
    ): List<MemoryEntry> {
        if (limit != null && limit <= 0) return emptyList()
        val latestFirst = synchronized(lock) { namespaces[namespace]?.values?.toList().orEmpty() }.asReversed()
        val wanted = words(query)
        val scored = latestFirst.map { entry -> entry to words(entry.content).count { it in wanted } }
        // The sort is stable, so entries that tie stay latest added first.
        val found =
            scored
                .filter { (_, score) -> wanted.isEmpty() || score > 0 }
                .sortedWith(
                    compareByDescending<Pair<MemoryEntry, Int>> { it.second }
                        .thenByDescending { it.first.timestamp.millisecondsSinceEpoch },
                ).map { it.first }
        return if (limit == null) found else found.take(limit)
    }

    override suspend fun deleteEntry(
        id: String,
        namespace: String,
    ) {
        synchronized(lock) { namespaces[namespace]?.remove(id) }
    }

    override suspend fun clearNamespace(namespace: String) {
        synchronized(lock) { namespaces.remove(namespace) }
    }

    private companion object {
        const val DEFAULT_NAMESPACE = "default"
    }
}
