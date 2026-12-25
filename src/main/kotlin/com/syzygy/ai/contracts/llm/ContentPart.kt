package com.syzygy.ai.contracts.llm

/** One piece of a message. */
sealed class ContentPart {
    data class Text(val text: String) : ContentPart()

    /** An image given either as a [url], or as base64 [data] with its [mimeType]. */
    data class Image(
        val url: String? = null,
        val data: String? = null,
        val mimeType: String? = null,
    ) : ContentPart() {
        init {
            require(if (url != null) data == null else data != null && mimeType != null) {
                "Image needs either url, or data and mimeType"
            }
        }
    }

    /** A file given as base64 [data]. */
    data class File(
        val data: String,
        val mimeType: String,
        val filename: String? = null,
    ) : ContentPart()

    /** Model reasoning. It is never sent back to the model. */
    data class Thinking(
        val text: String,
        val signature: String? = null,
    ) : ContentPart()
}

internal fun List<ContentPart>.joinedText(): String = filterIsInstance<ContentPart.Text>().joinToString("") { it.text }
