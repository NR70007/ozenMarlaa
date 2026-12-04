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
 * What a Gemini model makes of the conversation as text, beyond one line
 * (see `GeminiRefine`): what it is about, with the words and names it turns
 * on, shown over the captions and given to each line's rewrite; and a few
 * replies the deaf reader might give next.
 */
object GeminiConversation {
    /** A word as the recognizer wrote it, and the word that was most likely said. */
    data class Fix(val heard: String, val meant: String)

    /**
     * What the conversation may be about: [ideas], most likely first, since
     * misheard words leave more than one reading; the key words and names as
     * they should be spelled; and the words that look misheard, with the
     * word that fits.
     */
    data class Topic(val ideas: List<String>, val keywords: List<String>, val fixes: List<Fix> = emptyList()) {
        /** The most likely reading. */
        val text: String get() = ideas.first()

        constructor(text: String, keywords: List<String>) : this(listOf(text), keywords)
    }

    private const val MAX_KEYWORDS = 10
    private const val MAX_IDEAS = 3
    private const val MAX_FIXES = 8

    /**
     * How speech recognition goes wrong in a language that builds words
     * from a root and endings (Mongolian, Korean): the root comes through
     * and the ending doesn't, or a word that sounds alike takes its place.
     */
    const val MISHEARING = "Speech recognition often gets a word's root right but its ending wrong, " +
        "or writes a similar-sounding word instead. For a word that doesn't fit, find its root and the similar-sounding word " +
        "that makes sense here, with the ending the sentence needs."
    private const val MAX_REPLIES = 3

    fun topicPrompt(languageCode: String, previous: Topic?, lines: List<String>): String {
        val language = CloudSpeech.languageName(languageCode)
        val before = previous?.let {
            "Earlier it seemed to be about: ${it.ideas.joinToString(" / ")} (key words: ${it.keywords.joinToString(", ")}).\n\n"
        } ?: ""
        return "These are the latest live speech-recognition captions of a conversation in $language, shown to a deaf reader. " +
            "Some words are misheard. $MISHEARING " +
            "List the words that look misheard, each with the word most likely said. " +
            "Because some words may be wrong, give $MAX_IDEAS different possible readings of what the conversation is about now, " +
            "most likely first, each in at most 10 words of $language. " +
            "Also list up to $MAX_KEYWORDS key words and names it turns on (people, places, times, things), spelled correctly in $language. " +
            "Reply only with JSON: {\"ideas\": [\"...\", \"...\"], \"keywords\": [\"...\"], \"fixes\": [{\"heard\": \"...\", \"meant\": \"...\"}]}.\n\n" +
            before + "Captions:\n" + lines.joinToString("\n")
    }

    fun repliesPrompt(languageCode: String, topic: Topic?, lines: List<String>): String {
        val language = CloudSpeech.languageName(languageCode)
        val about = topic?.let { "The conversation is about: ${it.text}.\n\n" } ?: ""
        return "A deaf person reads live captions of a conversation in $language and replies by typing. " +
            "From the latest lines below, suggest $MAX_REPLIES short, natural replies she could give next, in $language, " +
            "in the first person, each under 12 words: different from each other (for example agreeing, asking something, a different answer). " +
            "Reply only with JSON: {\"replies\": [\"...\", \"...\", \"...\"]}.\n\n" +
            about + "Latest lines:\n" + lines.joinToString("\n")
    }

    fun request(model: String, apiKey: String, prompt: String): CloudHTTPRequest {
        val body = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", prompt) }) })
                        },
                    )
                },
            )
            put(
                "generationConfig",
                buildJsonObject {
                    put("temperature", 0.3)
                    put("responseMimeType", "application/json")
                },
            )
        }
        return CloudHTTPRequest(
            url = URI("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"),
            method = "POST",
            headers = mapOf("x-goog-api-key" to apiKey, "Content-Type" to "application/json"),
            body = body.toString().toByteArray(Charsets.UTF_8),
            timeoutSeconds = 20.0,
        )
    }

    fun topic(response: CloudHTTPResponse): Topic? {
        val fields = answer(response) ?: return null
        val one = (fields["topic"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val ideas = (strings(fields["ideas"]) + listOfNotNull(one))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= 160 }
            .distinct()
            .take(MAX_IDEAS)
        if (ideas.isEmpty()) return null
        val keywords = strings(fields["keywords"]).map { it.trim() }.filter { it.isNotEmpty() && it.length <= 40 }.distinct().take(MAX_KEYWORDS)
        val fixes = (fields["fixes"] as? JsonArray).orEmpty().mapNotNull { item ->
            val fix = item as? JsonObject ?: return@mapNotNull null
            val heard = (fix["heard"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            val meant = (fix["meant"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            Fix(heard, meant).takeIf { heard.isNotEmpty() && meant.isNotEmpty() && heard != meant && heard.length <= 40 && meant.length <= 40 }
        }.distinctBy { it.heard }.take(MAX_FIXES)
        return Topic(ideas, keywords, fixes)
    }

    private fun strings(element: kotlinx.serialization.json.JsonElement?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { word -> word.isString }?.content }

    fun replies(response: CloudHTTPResponse): List<String> {
        val fields = answer(response) ?: return emptyList()
        return (fields["replies"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { reply -> reply.isString }?.content?.trim() }
            .filter { it.isNotEmpty() && it.length <= 120 }
            .distinct()
            .take(MAX_REPLIES)
    }

    /** The JSON object a model answered with, its thinking left out; null for a failed or unreadable answer. */
    private fun answer(response: CloudHTTPResponse): JsonObject? {
        if (response.status !in 200..299) return null
        val reply = runCatching { Json.parseToJsonElement(String(response.body, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return null
        val candidate = (reply["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val parts = (candidate["content"] as? JsonObject)?.get("parts") as? JsonArray ?: return null
        val text = parts.joinToString("") { item ->
            val part = item as? JsonObject ?: return@joinToString ""
            if ((part["thought"] as? JsonPrimitive)?.content == "true") return@joinToString ""
            (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        }
        val json = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()
    }
}
