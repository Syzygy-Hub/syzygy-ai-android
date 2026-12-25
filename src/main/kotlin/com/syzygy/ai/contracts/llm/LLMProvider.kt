package com.syzygy.ai.contracts.llm

import kotlinx.coroutines.flow.Flow

interface LLMProvider {
    suspend fun complete(request: LLMRequest): LLMResponse

    /**
     * A cold flow: nothing is sent until it is collected, and errors are thrown to the collector.
     * Cancelling the collector aborts the underlying request.
     */
    fun stream(request: LLMRequest): Flow<LLMStreamEvent>
}
