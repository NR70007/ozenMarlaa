package com.arbelonson.ozen.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class GeminiRefineTest {
    private fun reply(json: String) = CloudHTTPResponse(
        200,
        """{"candidates":[{"content":{"parts":[{"text":"thinking","thought":true},{"text":${Json.encodeToString(kotlinx.serialization.serializer<String>(), json)}}]}}]}""".toByteArray(),
    )

    @Test
    fun `a line goes to the model as text with the lines before it, asking for JSON`() {
        val request = GeminiRefine.request(GeminiRefine.MODEL, "k", "mn", listOf("өмнөх мөр"), "эмч гурван цагт")
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent", request.url.toString())
        assertEquals("k", request.headers["x-goog-api-key"])
        val body = Json.parseToJsonElement(String(request.body!!)).jsonObject
        val prompt = body.getValue("contents").jsonArray[0].jsonObject.getValue("parts").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(prompt.contains("Mongolian (in Mongolian Cyrillic letters)"), prompt)
        assertTrue(prompt.contains("өмнөх мөр") && prompt.endsWith("эмч гурван цагт"), prompt)
        assertEquals("application/json", body.getValue("generationConfig").jsonObject.getValue("responseMimeType").jsonPrimitive.content)
    }

    @Test
    fun `the rewrite and key idea are read from the answer, an empty key is none`() {
        val line = "эмч гурван цагт хүлээж байгаа гэсэн"
        assertEquals(
            GeminiRefine.Result("Эмч гурван цагт хүлээж байгаа гэсэн.", "Эмч 3 цагт хүлээж байна."),
            GeminiRefine.result(reply("""{"text":"Эмч гурван цагт хүлээж байгаа гэсэн.","key":"Эмч 3 цагт хүлээж байна."}"""), line),
        )
        assertNull(GeminiRefine.result(reply("""{"text":"Эмч гурван цагт хүлээж байгаа гэсэн.","key":""}"""), line)?.keyIdea)
    }

    @Test
    fun `a failed request, an unreadable answer or a rewrite far from what was said is not used`() {
        val line = "эмч гурван цагт хүлээж байгаа гэсэн"
        assertNull(GeminiRefine.result(CloudHTTPResponse(503, ByteArray(0)), line))
        assertNull(GeminiRefine.result(reply("not json"), line))
        assertNull(GeminiRefine.result(reply("""{"text":"Эмч.","key":""}"""), line))
        assertNull(GeminiRefine.result(reply("""{"text":"${"үг ".repeat(60)}","key":""}"""), line))
    }

    @Test
    fun `a refined line takes the new words and key idea only while it still says what was sent`() = kotlinx.coroutines.test.runTest {
        val pipeline = captionPipeline(audio = FakeAudioCapturer(), engineFactory = { FakeEngine() }, embedder = FakeEmbedder(), recovery = AutoRecoveryPolicy.disabled())
        val id = java.util.UUID.randomUUID()
        pipeline.seedLinesForScreenshots(listOf(TranscriptSegment(id, "сайн уу", isCommitted = true, startTimestamp = 0.0, lastUpdateTimestamp = 0.0)))
        assertEquals(false, pipeline.refine(id, "өөр", "Сайн уу?", null))
        assertEquals(true, pipeline.refine(id, "сайн уу", "Сайн уу?", "Мэндчилгээ"))
        assertEquals("Сайн уу?", pipeline.segments.single().text)
        assertEquals("Мэндчилгээ", pipeline.segments.single().keyIdea)
    }
}
