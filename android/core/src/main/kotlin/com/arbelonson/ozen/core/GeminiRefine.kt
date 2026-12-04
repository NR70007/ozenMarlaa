package com.arbelonson.ozen.core

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A finished caption line, written again by a Gemini model as text: the
 * recognizer's obvious mistakes fixed and punctuation added, and its key
 * idea in one short sentence when the line is long. Only the words go,
 * never the audio, with the few lines before as context.
 */
object GeminiRefine {
    /** Careful and slow (about 6 s a line), and at times too busy to answer. */
    const val MODEL = "gemini-4-hydrogen"

    /** Asked when [MODEL] is busy or slow: about a second a line. */
    const val FALLBACK_MODEL = "gemini-3.5-flash-lite"

    data class Result(val text: String, val keyIdea: String?)

    fun prompt(languageCode: String, before: List<String>, line: String, topic: GeminiConversation.Topic? = null, names: List<String> = emptyList()): String {
        val language = CloudSpeech.languageName(languageCode)
        val about = topic?.let { known ->
            "The conversation may be about: ${known.ideas.joinToString(" / ")}. Words it turns on: ${known.keywords.joinToString(", ")}.\n" +
                (if (known.fixes.isEmpty()) "" else "Words misheard so far, and what was meant: ${known.fixes.joinToString(", ") { "${it.heard} → ${it.meant}" }}.\n")
        } ?: ""
        val known = VocabularyHints.normalized(names).take(50).takeIf { it.isNotEmpty() }?.let { "Names and words that may come up: ${it.joinToString(", ")}.\n" } ?: ""
        val context = about + known + (if (before.isEmpty()) "" else "Earlier lines, for context only:\n" + before.joinToString("\n") + "\n") + (if (about.isEmpty() && known.isEmpty() && before.isEmpty()) "" else "\n")
        return "These are live speech-recognition captions of a conversation in $language, shown to a deaf reader. " +
            "Rewrite the NEW line in $language with punctuation, fixing words the recognizer misheard, " +
            "using what the conversation is about to tell which word was meant. ${GeminiConversation.MISHEARING} " +
            "Do not translate, summarise, shorten or add anything, and keep every number, name and time. " +
            "Then give the line's key idea in one short $language sentence, only if the line is long or hard to follow; otherwise leave it empty. " +
            "Reply only with JSON: {\"text\": \"...\", \"key\": \"...\"}.\n\n" +
            context + "NEW line:\n" + line
    }

    fun request(
        model: String,
        apiKey: String,
        languageCode: String,
        before: List<String>,
        line: String,
        topic: GeminiConversation.Topic? = null,
        names: List<String> = emptyList(),
    ): CloudHTTPRequest {
        val body = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", prompt(languageCode, before, line, topic, names)) }) })
                        },
                    )
                },
            )
            put(
                "generationConfig",
                buildJsonObject {
                    put("temperature", 0)
                    put("responseMimeType", "application/json")
                },
            )
        }
        return CloudHTTPRequest(
            url = URI("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"),
            method = "POST",
            headers = mapOf("x-goog-api-key" to apiKey, "Content-Type" to "application/json"),
            body = body.toString().toByteArray(Charsets.UTF_8),
            timeoutSeconds = 15.0,
        )
    }

    /**
     * The model's rewrite of [line], or null when it gave none that can be
     * trusted: a failed request, an unreadable answer, or a "rewrite" much
     * shorter or longer than what was said, which would no longer be it.
     */
    fun result(response: CloudHTTPResponse, line: String): Result? {
        if (response.status !in 200..299) return null
        val reply = runCatching { Json.parseToJsonElement(String(response.body, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return null
        val candidate = (reply["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val parts = (candidate["content"] as? JsonObject)?.get("parts") as? JsonArray ?: return null
        val answer = parts.joinToString("") { item ->
            val part = item as? JsonObject ?: return@joinToString ""
            if ((part["thought"] as? JsonPrimitive)?.content == "true") return@joinToString ""
            (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        }
        val json = answer.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val fields = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
        val text = (fields["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val key = (fields["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        if (text.isEmpty()) return null
        val heard = line.trim().length.coerceAtLeast(1)
        if (text.length > heard * 2 + 20 || text.length * 2 < heard) return null
        return Result(text, key?.takeIf { it != text })
    }
}
