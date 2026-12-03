package com.arbelonson.ozen

import android.content.Context
import com.arbelonson.ozen.core.CloudHTTP
import com.arbelonson.ozen.core.CloudHTTPResponse
import com.arbelonson.ozen.core.CloudProvider
import com.arbelonson.ozen.core.GeminiConversation
import com.arbelonson.ozen.core.GeminiRefine
import com.arbelonson.ozen.core.TranscriptSegment
import com.arbelonson.ozen.core.UrlConnectionCloudHTTP
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Whether finished lines go to Gemini to be written again with their key idea; on unless turned off in Settings. */
object RefineSetting {
    private const val FILE = "ozen_refine"
    private const val KEY = "enabled"

    @Volatile
    private var state: MutableStateFlow<Boolean>? = null

    private fun stored(context: Context): MutableStateFlow<Boolean> = state ?: synchronized(this) {
        state ?: MutableStateFlow(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, true)).also { state = it }
    }

    fun enabled(context: Context): StateFlow<Boolean> = stored(context).asStateFlow()

    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        stored(context).value = on
    }
}

/** Replies Gemini suggests for the Say screen, and whether it is still being asked. */
data class ReplySuggestions(val replies: List<String> = emptyList(), val asking: Boolean = false)

/**
 * Sends each finished line, once, to Gemini with the few lines before it,
 * what the conversation is about and her names list, one line at a time,
 * and hands back its rewrite (see `GeminiRefine`). Every few lines it asks
 * what the conversation is about now (see `GeminiConversation`), for the
 * line over the captions and for the next rewrites; on the Say screen it
 * asks for replies she might give. Lines from before the app started (a
 * recent conversation shown again) are left as they were. Without a Gemini
 * key nothing is sent.
 */
class CaptionRefiner(
    private val context: Context,
    private val cloudKeys: CloudKeyStore,
    private val scope: CoroutineScope,
    private val apply: (id: UUID, heard: String, result: GeminiRefine.Result) -> Unit,
    private val http: CloudHTTP = UrlConnectionCloudHTTP(),
) {
    private class Line(val id: UUID, val text: String, val before: List<String>, val languageCode: String, val names: List<String>)

    private val startedAt = System.currentTimeMillis() / 1_000.0
    private val sent = HashSet<UUID>()
    private val queue = Channel<Line>(Channel.UNLIMITED)

    private val topicState = MutableStateFlow<GeminiConversation.Topic?>(null)

    /** What the conversation is about now, as Gemini last said; null before it has said. */
    val topic: StateFlow<GeminiConversation.Topic?> = topicState.asStateFlow()

    private val suggestionState = MutableStateFlow(ReplySuggestions())
    val suggestions: StateFlow<ReplySuggestions> = suggestionState.asStateFlow()

    @Volatile
    private var recent: List<String> = emptyList()

    @Volatile
    private var language: String = "mn"
    private var linesSinceTopic = 0
    private var asking: Job? = null
    private var suggesting: Job? = null

    init {
        scope.launch(Dispatchers.IO) {
            for (line in queue) refine(line)
        }
    }

    /** Called on the main thread with the lines as they stand; queues the ones newly finished. */
    fun consider(segments: List<TranscriptSegment>, languageCode: String, names: List<String>) {
        language = languageCode
        if (segments.isEmpty()) {
            // Captions cleared: the next conversation is about something else.
            recent = emptyList()
            topicState.value = null
            linesSinceTopic = 0
            return
        }
        if (!RefineSetting.enabled(context).value) return
        recent = segments.filter { it.isCommitted && it.lastUpdateTimestamp >= startedAt }.takeLast(RECENT_FOR_TOPIC).map { it.text }
        val from = (segments.size - RECENT).coerceAtLeast(0)
        for (index in from until segments.size) {
            val segment = segments[index]
            if (!segment.isSettled || segment.id in sent || segment.lastUpdateTimestamp < startedAt) continue
            if (segment.text.trim().split(Regex("\\s+")).size < MIN_WORDS) continue
            sent += segment.id
            val before = segments.subList((index - CONTEXT).coerceAtLeast(0), index).filter { it.isCommitted }.map { it.text }
            queue.trySend(Line(segment.id, segment.text, before, languageCode, names))
            linesSinceTopic += 1
        }
        val due = if (topicState.value == null) linesSinceTopic >= FIRST_TOPIC_AFTER else linesSinceTopic >= TOPIC_EVERY
        if (due && asking?.isActive != true && recent.isNotEmpty()) {
            linesSinceTopic = 0
            val lines = recent
            asking = scope.launch(Dispatchers.IO) { askTopic(languageCode, lines) }
        }
    }

    /** Asks for replies she might give to the latest lines, for the Say screen. */
    fun suggestReplies() {
        if (!RefineSetting.enabled(context).value) return
        val lines = recent.takeLast(RECENT_FOR_REPLIES)
        if (lines.isEmpty()) {
            suggestionState.value = ReplySuggestions()
            return
        }
        suggesting?.cancel()
        suggestionState.value = suggestionState.value.copy(asking = true)
        val about = topicState.value
        val languageCode = language
        suggesting = scope.launch(Dispatchers.IO) {
            val replies = ask(GeminiConversation.repliesPrompt(languageCode, about, lines))?.let(GeminiConversation::replies).orEmpty()
            suggestionState.value = ReplySuggestions(replies.ifEmpty { suggestionState.value.replies }, asking = false)
        }
    }

    private suspend fun askTopic(languageCode: String, lines: List<String>) {
        val topic = ask(GeminiConversation.topicPrompt(languageCode, topicState.value, lines))?.let(GeminiConversation::topic) ?: return
        topicState.value = topic
    }

    /** Hydrogen's answer to [prompt], or the faster model's when Hydrogen is busy or slow; null when neither answers. */
    private suspend fun ask(prompt: String): CloudHTTPResponse? {
        val key = runCatching { cloudKeys.read(CloudProvider.Gemini) }.getOrNull() ?: return null
        for ((model, seconds) in listOf(GeminiRefine.MODEL to PRIMARY_SECONDS, GeminiRefine.FALLBACK_MODEL to FALLBACK_SECONDS)) {
            val response = withTimeoutOrNull(seconds * 1_000L) {
                runCatching { http.send(GeminiConversation.request(model, key, prompt)) }.getOrNull()
            } ?: continue
            if (response.status in 200..299) return response
        }
        return null
    }

    private suspend fun refine(line: Line) {
        val key = runCatching { cloudKeys.read(CloudProvider.Gemini) }.getOrNull() ?: return
        val about = topicState.value
        for ((model, seconds) in listOf(GeminiRefine.MODEL to PRIMARY_SECONDS, GeminiRefine.FALLBACK_MODEL to FALLBACK_SECONDS)) {
            val response = withTimeoutOrNull(seconds * 1_000L) {
                runCatching { http.send(GeminiRefine.request(model, key, line.languageCode, line.before, line.text, about, line.names)) }.getOrNull()
            } ?: continue
            val result = GeminiRefine.result(response, line.text) ?: continue
            withContext(Dispatchers.Main) { apply(line.id, line.text, result) }
            return
        }
    }

    private companion object {
        const val RECENT = 6
        const val CONTEXT = 3
        const val MIN_WORDS = 2
        const val FIRST_TOPIC_AFTER = 2
        const val TOPIC_EVERY = 4
        const val RECENT_FOR_TOPIC = 12
        const val RECENT_FOR_REPLIES = 8
        const val PRIMARY_SECONDS = 12L
        const val FALLBACK_SECONDS = 8L
    }
}
