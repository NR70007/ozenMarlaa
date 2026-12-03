package com.arbelonson.ozen.core

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object GeminiSpeech {
    const val MODEL = "gemini-3.5-transcribe"
    val interactionsURL: URI = URI("https://generativelanguage.googleapis.com/v1beta/interactions")
    val keyURL: URI = URI("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1")
    val languageTags: Map<String, String> = mapOf(
        "he" to "he-IL", "en" to "en-US", "ar" to "ar-EG", "ru" to "ru-RU", "am" to "am-ET", "fr" to "fr-FR",
        "es" to "es-ES", "uk" to "uk-UA", "de" to "de-DE", "pt" to "pt-PT", "zh" to "cmn-Hans-CN", "hi" to "hi-IN",
        "mn" to "mn-MN", "ko" to "ko-KR",
    )
    internal const val MAXIMUM_TERMS = 100

    /**
     * Whether [model] is a name to send to Google: the transcription model,
     * or any general Gemini model the key lists (see [modelsRequest]).
     */
    fun offers(model: String): Boolean = model == MODEL || (model.startsWith("gemini-") && model.none { it == '/' || it.isWhitespace() })

    fun request(model: String, apiKey: String, wav: ByteArray, languageCode: String, vocabulary: List<String>): CloudHTTPRequest =
        if (model == MODEL) transcriptionRequest(model, apiKey, wav, languageCode, vocabulary) else generateRequest(model, apiKey, wav, languageCode, vocabulary)

    /**
     * A general Gemini model gets the audio with the same written
     * instructions OpenRouter's models get ([CloudSpeech.prompt]), through
     * Google's own generateContent, with the same key as the transcription
     * model.
     */
    fun generateRequest(model: String, apiKey: String, wav: ByteArray, languageCode: String, vocabulary: List<String>): CloudHTTPRequest {
        val body = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "parts",
                                buildJsonArray {
                                    add(buildJsonObject { put("text", CloudSpeech.prompt(languageCode, vocabulary)) })
                                    add(
                                        buildJsonObject {
                                            put(
                                                "inline_data",
                                                buildJsonObject {
                                                    put("mime_type", "audio/wav")
                                                    put("data", Base64.getEncoder().encodeToString(wav))
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
            put("generationConfig", buildJsonObject { put("temperature", 0) })
        }
        return CloudHTTPRequest(
            url = URI("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"),
            method = "POST",
            headers = mapOf("x-goog-api-key" to apiKey, "Content-Type" to "application/json"),
            body = body.toString().toByteArray(Charsets.UTF_8),
            timeoutSeconds = 20.0,
        )
    }

    /** The models the key may use, for the model list in Settings. */
    fun modelsRequest(apiKey: String): CloudHTTPRequest = CloudHTTPRequest(
        url = URI("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000"),
        headers = mapOf("x-goog-api-key" to apiKey),
        timeoutSeconds = 10.0,
    )

    /** A model Settings can offer: its code and the name Google gives it. */
    data class Model(val id: String, val name: String)

    private val notForSpeech = listOf("embed", "image", "imagen", "tts", "live", "native-audio", "robotics", "computer-use", "veo", "aqa")

    /**
     * The general Gemini models in Google's list that answer generateContent,
     * newest first by name; image, speech-out, live and embedding models
     * can't write captions. Empty when the reply can't be read.
     */
    fun models(response: CloudHTTPResponse): List<Model> {
        if (response.status !in 200..299) return emptyList()
        val reply = runCatching { Json.parseToJsonElement(String(response.body, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return emptyList()
        val list = reply["models"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { entry ->
            val model = entry as? JsonObject ?: return@mapNotNull null
            val id = (model["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.removePrefix("models/") ?: return@mapNotNull null
            val methods = (model["supportedGenerationMethods"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
            if (!offers(id) || id == MODEL || "generateContent" !in methods || notForSpeech.any { it in id }) return@mapNotNull null
            val name = (model["displayName"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: id
            Model(id, name)
        }.distinctBy { it.id }.sortedByDescending { it.id }
    }

    private fun transcriptionRequest(model: String, apiKey: String, wav: ByteArray, languageCode: String, vocabulary: List<String>): CloudHTTPRequest {
        val terms = VocabularyHints.normalized(vocabulary).take(MAXIMUM_TERMS)
        val config = buildJsonObject {
            languageTags[languageCode]?.let { tag -> put("language_codes", buildJsonArray { add(JsonPrimitive(tag)) }) }
            if (terms.isNotEmpty()) put("custom_vocabulary", buildJsonArray { terms.forEach { add(JsonPrimitive(it)) } })
        }
        val body = buildJsonObject {
            put("model", model)
            put(
                "input",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "audio")
                            put("mime_type", "audio/wav")
                            put("data", Base64.getEncoder().encodeToString(wav))
                        },
                    )
                },
            )
            put("generation_config", buildJsonObject { put("transcription_config", config) })
        }
        return CloudHTTPRequest(
            url = interactionsURL,
            method = "POST",
            headers = mapOf("x-goog-api-key" to apiKey, "Content-Type" to "application/json"),
            body = body.toString().toByteArray(Charsets.UTF_8),
            timeoutSeconds = 20.0,
        )
    }

    fun transcript(response: CloudHTTPResponse): String {
        if (response.status !in 200..299) throw failure(response)
        generatedText(response.body)?.let { return it }
        val steps = try {
            readSteps(response.body)
        } catch (_: ReplyUnreadable) {
            throw CloudSpeechError.BadReply
        }
        var text = ""
        for (step in steps) {
            if (step.type != null && step.type != "model_output") continue
            for (part in step.content) {
                if (part.type != null && part.type != "text") continue
                text += part.text ?: ""
            }
        }
        return text
    }

    fun failure(response: CloudHTTPResponse): CloudSpeechError = when (response.status) {
        400 -> {
            val body = String(response.body, Charsets.UTF_8)
            if (body.contains("API_KEY_INVALID") || body.contains("API key not valid")) CloudSpeechError.KeyRejected else CloudSpeechError.ServerTrouble(400)
        }
        401, 403 -> CloudSpeechError.KeyRejected
        402 -> CloudSpeechError.OutOfCredit
        429 -> CloudSpeechError.RateLimited
        else -> CloudSpeechError.ServerTrouble(response.status)
    }

    /**
     * generateContent's answer: the text parts of the first candidate,
     * leaving out the model's thinking. Null when the reply is not one
     * (the transcription model answers with steps instead).
     */
    private fun generatedText(body: ByteArray): String? {
        val reply = runCatching { Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject }.getOrNull() ?: return null
        if ("candidates" !in reply && "promptFeedback" !in reply) return null
        val candidate = (reply["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return ""
        val parts = ((candidate["content"] as? JsonObject)?.get("parts") as? JsonArray) ?: return ""
        return parts.joinToString("") { item ->
            val part = item as? JsonObject ?: return@joinToString ""
            if ((part["thought"] as? JsonPrimitive)?.content == "true") return@joinToString ""
            (part["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        }
    }

    fun keyCheckRequest(apiKey: String): CloudHTTPRequest =
        CloudHTTPRequest(url = keyURL, headers = mapOf("x-goog-api-key" to apiKey), timeoutSeconds = 10.0)

    private class ReplyUnreadable : Exception()

    private class Part(val type: String?, val text: String?)

    private class Step(val type: String?, val content: List<Part>)

    private fun text(element: JsonElement?): String? {
        if (element == null || element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: throw ReplyUnreadable()
        if (!primitive.isString) throw ReplyUnreadable()
        return primitive.content
    }

    private fun readSteps(body: ByteArray): List<Step> {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            val reply = Json.parseToJsonElement(decoder.decode(ByteBuffer.wrap(body)).toString()) as? JsonObject ?: throw ReplyUnreadable()
            val steps = reply["steps"]
            if (steps == null || steps is JsonNull) return emptyList()
            return (steps as? JsonArray ?: throw ReplyUnreadable()).map { entry ->
                val step = entry as? JsonObject ?: throw ReplyUnreadable()
                val content = step["content"]
                val parts = if (content == null || content is JsonNull) {
                    emptyList()
                } else {
                    (content as? JsonArray ?: throw ReplyUnreadable()).map { item ->
                        val part = item as? JsonObject ?: throw ReplyUnreadable()
                        Part(text(part["type"]), text(part["text"]))
                    }
                }
                Step(text(step["type"]), parts)
            }
        } catch (_: CharacterCodingException) {
            throw ReplyUnreadable()
        } catch (_: SerializationException) {
            throw ReplyUnreadable()
        } catch (_: IllegalArgumentException) {
            throw ReplyUnreadable()
        }
    }
}
