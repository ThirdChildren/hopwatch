// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** `dns_queries.answers`: a JSON array of at most [MAX] strings (docs/DATA_MODEL.md). */
object AnswersJson {
    const val MAX: Int = 16

    fun encode(answers: List<String>): String = JsonArray(answers.take(MAX).map(::JsonPrimitive)).toString()

    /** Never throws: a malformed column reads as no answers. */
    fun decode(text: String): List<String> =
        try {
            (Json.parseToJsonElement(text) as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                .orEmpty()
        } catch (_: SerializationException) {
            emptyList()
        }
}
