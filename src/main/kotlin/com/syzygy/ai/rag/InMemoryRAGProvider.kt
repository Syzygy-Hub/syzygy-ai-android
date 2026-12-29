package com.syzygy.ai.rag

import com.syzygy.ai.contracts.rag.RAGChunk
import com.syzygy.ai.contracts.rag.RAGOptions
import com.syzygy.ai.contracts.rag.RAGProvider
import com.syzygy.ai.memory.words

/**
 * A [RAGProvider] that keeps documents in memory only. Safe to call from several threads.
 *
 * A document's score is the share (0 to 1) of the query's different words that it has; documents with
 * none are left out. Then [RAGOptions.scoreThreshold], every [RAGOptions.metadata] pair and
 * [RAGOptions.maxResults] apply. Documents with the same score keep the order added. A query without
 * words returns nothing.
 */
class InMemoryRAGProvider : RAGProvider {
    private class Document(
        val id: String,
        val text: String,
        val metadata: Map<String, String>,
    )

    private val lock = Any()
    private val documents = LinkedHashMap<String, Document>()

    /** Adds a document. One with the same [id] is replaced and moves to the end. */
    fun add(
        id: String,
        text: String,
        metadata: Map<String, String> = emptyMap(),
    ) {
        synchronized(lock) {
            documents.remove(id)
            documents[id] = Document(id, text, metadata.toMap())
        }
    }

    override suspend fun retrieve(
        query: String,
        options: RAGOptions,
    ): List<RAGChunk> {
        val wanted = words(query)
        if (wanted.isEmpty()) return emptyList()
        val threshold = options.scoreThreshold
        return synchronized(lock) { documents.values.toList() }
            .mapNotNull { document ->
                val matched = words(document.text).count { it in wanted }
                val score = matched.toDouble() / wanted.size
                val wantedMetadata = options.metadata.all { document.metadata[it.key] == it.value }
                if (matched == 0 || (threshold != null && score < threshold) || !wantedMetadata) {
                    null
                } else {
                    RAGChunk(document.id, document.text, score, document.metadata, documentId = document.id)
                }
            }.sortedByDescending { it.score }
            .take(options.maxResults)
    }
}
