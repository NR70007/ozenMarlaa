package com.arbelonson.ozen

import android.content.Context
import com.arbelonson.ozen.core.CloudHTTP
import com.arbelonson.ozen.core.CloudProvider
import com.arbelonson.ozen.core.GeminiRefine
import com.arbelonson.ozen.core.TranscriptSegment
import com.arbelonson.ozen.core.UrlConnectionCloudHTTP
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

/**
 * Sends each finished line, once, to Gemini with the few lines before it,
 * one line at a time, and hands back its rewrite (see `GeminiRefine`).
 * Lines from before the app started (a recent conversation shown again)
 * are left as they were. Without a Gemini key nothing is sent.
 */
class CaptionRefiner(
    private val context: Context,
    private val cloudKeys: CloudKeyStore,
    private val scope: CoroutineScope,
    private val apply: (id: UUID, heard: String, result: GeminiRefine.Result) -> Unit,
    private val http: CloudHTTP = UrlConnectionCloudHTTP(),
) {
    private class Job(val id: UUID, val text: String, val before: List<String>, val languageCode: String)

    private val startedAt = System.currentTimeMillis() / 1_000.0
    private val sent = HashSet<UUID>()
    private val queue = Channel<Job>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for (job in queue) refine(job)
        }
    }

    /** Called on the main thread with the lines as they stand; queues the ones newly finished. */
    fun consider(segments: List<TranscriptSegment>, languageCode: String) {
        if (!RefineSetting.enabled(context).value) return
        val from = (segments.size - RECENT).coerceAtLeast(0)
        for (index in from until segments.size) {
            val segment = segments[index]
            if (!segment.isSettled || segment.id in sent || segment.lastUpdateTimestamp < startedAt) continue
            if (segment.text.trim().split(Regex("\\s+")).size < MIN_WORDS) continue
            sent += segment.id
            val before = segments.subList((index - CONTEXT).coerceAtLeast(0), index).filter { it.isCommitted }.map { it.text }
            queue.trySend(Job(segment.id, segment.text, before, languageCode))
        }
    }

    private suspend fun refine(job: Job) {
        val key = runCatching { cloudKeys.read(CloudProvider.Gemini) }.getOrNull() ?: return
        for ((model, seconds) in listOf(GeminiRefine.MODEL to PRIMARY_SECONDS, GeminiRefine.FALLBACK_MODEL to FALLBACK_SECONDS)) {
            val response = withTimeoutOrNull(seconds * 1_000L) {
                runCatching { http.send(GeminiRefine.request(model, key, job.languageCode, job.before, job.text)) }.getOrNull()
            } ?: continue
            val result = GeminiRefine.result(response, job.text) ?: continue
            withContext(Dispatchers.Main) { apply(job.id, job.text, result) }
            return
        }
    }

    private companion object {
        const val RECENT = 6
        const val CONTEXT = 3
        const val MIN_WORDS = 2
        const val PRIMARY_SECONDS = 12L
        const val FALLBACK_SECONDS = 8L
    }
}
