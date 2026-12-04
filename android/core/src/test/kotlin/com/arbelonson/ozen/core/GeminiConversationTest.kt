package com.arbelonson.ozen.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class GeminiConversationTest {
    private fun reply(json: String) = CloudHTTPResponse(
        200,
        """{"candidates":[{"content":{"parts":[{"text":${Json.encodeToString(kotlinx.serialization.serializer<String>(), json)}}]}}]}""".toByteArray(),
    )

    @Test
    fun `the topic is asked from the latest lines and read with its key words`() {
        val prompt = GeminiConversation.topicPrompt("mn", GeminiConversation.Topic("Эмнэлэг", listOf("эмч")), listOf("эмч гурван цагт"))
        assertTrue(prompt.contains("Mongolian") && prompt.contains("Эмнэлэг") && prompt.endsWith("эмч гурван цагт"), prompt)
        val body = Json.parseToJsonElement(String(GeminiConversation.request("gemini-4-hydrogen", "k", prompt).body!!)).jsonObject
        assertEquals(prompt, body.getValue("contents").jsonArray[0].jsonObject.getValue("parts").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(
            GeminiConversation.Topic("Эмнэлэг, дэлгүүр", listOf("эмч", "3 цаг", "талх")),
            GeminiConversation.topic(reply("""{"topic":"Эмнэлэг, дэлгүүр","keywords":["эмч","3 цаг","талх","эмч",""]}""")),
        )
        assertNull(GeminiConversation.topic(reply("""{"topic":""}""")))
        assertNull(GeminiConversation.topic(CloudHTTPResponse(503, ByteArray(0))))
    }

    @Test
    fun `at most three different replies are read, and none from a failed answer`() {
        assertEquals(
            listOf("Тийм, явъя", "Хэдэн цагт?", "Би завгүй"),
            GeminiConversation.replies(reply("""{"replies":["Тийм, явъя","Хэдэн цагт?","Тийм, явъя","Би завгүй","Дөрөв дэх"]}""")),
        )
        assertEquals(emptyList(), GeminiConversation.replies(reply("not json")))
        assertEquals(emptyList(), GeminiConversation.replies(CloudHTTPResponse(429, ByteArray(0))))
    }

    @Test
    fun `a line's rewrite is told the topic and her names`() {
        val prompt = GeminiRefine.prompt("mn", listOf("өмнөх"), "шинэ мөр", GeminiConversation.Topic("Эмнэлэг", listOf("эмч")), listOf("Болд"))
        assertTrue(prompt.contains("Эмнэлэг") && prompt.contains("эмч") && prompt.contains("Болд") && prompt.endsWith("шинэ мөр"), prompt)
    }

    @Test
    fun `several readings and the misheard words with the words meant are read, the likeliest first`() {
        val topic = GeminiConversation.topic(
            reply("""{"ideas":["Эмнэлэгт очих","Эмчид үзүүлэх","Эмнэлэгт очих"],"keywords":["эмч"],"fixes":[{"heard":"эмнэлгээр","meant":"эмнэлэгт"},{"heard":"эмч","meant":"эмч"},{"heard":"","meant":"x"}]}"""),
        )!!
        assertEquals(listOf("Эмнэлэгт очих", "Эмчид үзүүлэх"), topic.ideas)
        assertEquals("Эмнэлэгт очих", topic.text)
        assertEquals(listOf(GeminiConversation.Fix("эмнэлгээр", "эмнэлэгт")), topic.fixes)
        val prompt = GeminiConversation.topicPrompt("mn", topic, listOf("мөр"))
        assertTrue(prompt.contains("root") && prompt.contains("Эмчид үзүүлэх"), prompt)
        val rewrite = GeminiRefine.prompt("mn", emptyList(), "мөр", topic)
        assertTrue(rewrite.contains("эмнэлгээр → эмнэлэгт") && rewrite.contains("root"), rewrite)
    }
}
