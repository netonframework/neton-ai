package neton.ai.adapter

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import neton.ai.*
import neton.ai.adapter.anthropic.AnthropicProvider
import neton.ai.adapter.gemini.GeminiProvider
import neton.ai.adapter.openaicompatible.OpenAiCompatibleProvider
import neton.ai.protocol.transport.aws.SigV4
import neton.ai.provider.AiProvider
import neton.ai.testkit.bodyText
import neton.ai.testkit.jsonResponse
import neton.http.client.HttpClientMethod.Post
import neton.http.client.HttpClientStreamChunk
import neton.http.testkit.ScriptedHttpClient
import kotlin.test.*

class Providers04Test {
    private val model = AiModelId("p", "m")
    private val chat = """{"id":"c","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
    private val google = """{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""
    private fun mock(body: String) = ScriptedHttpClient().on(Post, "") { jsonResponse(200, body) }
    private fun client(p: AiProvider) = AiClient.create {
        provider(p)
        routing { defaultModel = "p:m" }
    }
    private fun open(http: ScriptedHttpClient) = client(OpenAiCompatibleProvider("p", http, "https://test/v1", "key"))
    private fun ScriptedHttpClient.body() = Json.parseToJsonElement(recorded.single().bodyText()!!).jsonObject

    @Test fun compactPreservesOpaqueOutput() = runTest {
        val http = mock("""{"id":"x","output":[{"type":"compaction","encrypted_content":"opaque"}],"usage":{"input_tokens":5,"output_tokens":2,"total_tokens":7}}""")
        val result = open(http).compact(CompactRequest(model, previousResponseId = "resp"))
        assertEquals("https://test/v1/responses/compact", http.recorded.single().url)
        assertEquals(JsonPrimitive("resp"), http.body()["previous_response_id"])
        assertEquals("7", result.usage.totalTokens.toString())
        val next = mock(result.raw.toString())
        open(next).compact(CompactRequest(model, result.output))
        assertEquals(result.output, next.body()["input"])
        assertContains(next.body().toString(), "opaque")
    }

    @Test fun compactRejectsBadInputAndEmptyOutput() = runTest {
        assertFailsWith<IllegalArgumentException> { CompactRequest(model) }
        assertFailsWith<IllegalArgumentException> { CompactRequest(model, JsonPrimitive("hi"), options = buildJsonObject { put("model","other") }) }
        assertFailsWith<AiException> { open(mock("""{"id":"x","output":[]}""")).compact(CompactRequest(model, JsonPrimitive("hi"))) }
    }

    private val verdict = """{"id":"r","model":"m","results":[{"flagged":true,"categories":{"hate":true},"category_scores":{"hate":0.8},"category_applied_input_types":{"hate":["text"]}}]}"""

    @Test fun moderationCombinesTextAndImage() = runTest {
        val http = mock(verdict)
        val result = open(http).moderate(ModerationRequest(model, listOf(
            ModerationInput.Text("hello"), ModerationInput.Image(MediaSource.Bytes(byteArrayOf(1), "image/png"))
        )))
        assertTrue(result.flagged)
        assertEquals(0.8, result.results.single().scores["hate"])
        assertEquals(listOf("text"), result.results.single().appliedInputTypes["hate"])
        assertEquals("https://test/v1/moderations", http.recorded.single().url)
        assertContains(http.body().toString(), "data:image/png;base64,AQ==")
    }

    @Test fun moderationRejectsPartialOrInvalidDecisions() = runTest {
        val text = ModerationInput.Text("hi")
        assertFailsWith<AiException> { open(mock(verdict)).moderate(ModerationRequest(model, listOf(text,text))) }
        for (bad in listOf(verdict.replace("0.8","1.1"), verdict.replace("true","null"), "{}")) {
            assertFailsWith<AiException> { open(mock(bad)).moderate(ModerationRequest(model,"hello")) }
        }
    }

    @Test fun vendorRoutesAndThinking() = runTest {
        for (v in Vendor.entries) {
            val http = mock(chat)
            val result = client(VendorProvider("p", v, http, "key")).generate {
                user("hi")
                reasoning = AiReasoning.High
                promptCache("other", PromptCache.OpenAI("private"))
            }
            assertEquals("ok", result.text)
            assertEquals(v.origin + v.chatBase + "/chat/completions", http.recorded.single().url)
            assertFalse("private" in http.body().toString())
            when (v) {
                Vendor.Qwen, Vendor.SiliconFlow -> assertEquals(JsonPrimitive(true), http.body()["enable_thinking"])
                Vendor.DeepSeek, Vendor.Kimi, Vendor.Doubao, Vendor.GLM -> assertContains(http.body().toString(), "enabled")
                else -> Unit
            }
        }
    }

    @Test fun scopedCaches() = runTest {
        val http = mock(chat)
        open(http).generate { user("hi"); promptCache("p", PromptCache.OpenAI("prefix","24h")) }
        assertEquals(JsonPrimitive("24h"), http.body()["prompt_cache_retention"])
        val g = mock(google)
        client(GeminiProvider("p", g, apiKey = "test")).generate {
            user("hi"); promptCache("p", PromptCache.Gemini("cachedContents/c")); reasoningBudgetTokens = 1024
        }
        assertEquals(JsonPrimitive("cachedContents/c"), g.body()["cachedContent"])
        assertContains(g.body().toString(), "thinkingBudget")
        val a = mock("""{"id":"a","type":"message","role":"assistant","model":"m","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}""")
        client(AnthropicProvider("p", a, apiKey = "test")).generate {
            instructions = "rules"; user("hi"); promptCache("p", PromptCache.Anthropic("1h", systemOnly = true))
        }
        assertContains(a.body().getValue("system").toString(), "1h")
        assertFalse("cache_control" in a.body())
        assertFailsWith<IllegalArgumentException> { PromptCache.Anthropic("24h") }
    }

    @Test fun hostedRequests() = runTest {
        val b = mock("""{"output":{"message":{"role":"assistant","content":[{"text":"ok"}]}},"stopReason":"end_turn"}""")
        val aws = BedrockProvider("p", b, "us-east-1", SigV4.Credentials("demo","secret"))
        assertEquals("ok", client(aws).generate { user("hi") }.text)
        assertContains(b.recorded.single().headers["Authorization"]!!, "AWS4-HMAC-SHA256")
        val g = mock(google)
        client(VertexProvider("p",g,"project","us-central1","token")).generate { user("hi") }
        assertContains(g.recorded.single().url, "/publishers/google/models/m:generateContent")
        val a = mock(chat)
        client(AzureProvider("p",a,"https://test","key")).generate { user("hi") }
        assertContains(a.recorded.single().url, "/deployments/m/chat/completions")
    }

    @Test fun ollamaByteStream() = runTest {
        val lines = """{"message":{"role":"assistant","thinking":"想"},"done":false}
{"message":{"role":"assistant","content":"你好"},"done":false}
{"message":{"role":"assistant","content":""},"done":true,"prompt_eval_count":2,"eval_count":1}"""
        val http = ScriptedHttpClient().onStream(Post,"http://localhost:11434/api/chat") {
            lines.encodeToByteArray().map { HttpClientStreamChunk.Bytes(byteArrayOf(it)) } +
                HttpClientStreamChunk.End(neton.core.http.HttpHeaders.of())
        }
        val parts = client(OllamaProvider("p",http)).stream { user("hi") }.toList()
        assertEquals("想", parts.filterIsInstance<AiStreamPart.ReasoningDelta>().single().text)
        val result = parts.filterIsInstance<AiStreamPart.Finish>().single().result
        assertEquals("你好", result.text)
        assertEquals("3", result.usage.totalTokens.toString())
    }

    @Test fun nativeImageEndpoints() = runTest {
        val link = "https://cdn.example/image.png"
        for ((vendor,path) in mapOf(
            Vendor.Qwen to "/api/v1/services/aigc/multimodal-generation/generation",
            Vendor.Doubao to "/api/v3/images/generations",
            Vendor.MiniMax to "/v1/image_generation",
            Vendor.GLM to "/api/paas/v4/images/generations",
            Vendor.SiliconFlow to "/v1/images/generations",
            Vendor.XAI to "/v1/images/generations"
        )) {
            val http = mock(when (vendor) {
                Vendor.Qwen -> """{"output":{"choices":[{"message":{"content":[{"image":"$link"}]}}]}}"""
                Vendor.MiniMax -> """{"data":{"image_urls":["$link"]}}"""
                Vendor.SiliconFlow -> """{"images":[{"url":"$link"}]}"""
                else -> """{"data":[{"url":"$link"}]}"""
            })
            val ai = client(VendorProvider("p",vendor,http,"key"))
            val output = ai.generateImage(ImageRequest(model,"draw")).outputs.single()
            assertIs<MediaOutput.Url>(output)
            assertEquals(vendor.origin + path, http.recorded.single().url)
            assertContains(http.body().toString(),"draw")
        }
        val azure = mock("""{"data":[{"b64_json":"AQI="}]}""")
        val ai = client(AzureProvider("p",azure,"https://test","key"))
        assertIs<MediaOutput.File>(ai.generateImage(ImageRequest(model,"draw")).outputs.single())
        assertContains(azure.recorded.single().url, "/deployments/m/images/generations")
    }

    @Test fun googleImagesAndImagen() = runTest {
        val http = mock("""{"candidates":[{"content":{"parts":[{"text":"ok"},{"inlineData":{"mimeType":"image/png","data":"AQI="}}]}}]}""")
        val ai = client(GeminiProvider("p",http,apiKey = "key"))
        assertIs<MediaOutput.File>(ai.generateImage(ImageRequest(model,"draw")).outputs.single())
        assertContains(http.recorded.single().url,"/models/m:generateContent")
        val v = mock("""{"predictions":[{"mimeType":"image/png","bytesBase64Encoded":"AQI="}]}""")
        val vertex = client(VertexProvider("p",v,"project","us-central1","token"))
        val result = vertex.generateImage(ImageRequest(AiModelId("p","imagen-3"),"draw"))
        assertIs<MediaOutput.File>(result.outputs.single())
        assertContains(v.recorded.single().url, "/models/imagen-3:predict")
    }

    @Test fun explicitThinkingOffAndBudgets() = runTest {
        for (vendor in listOf(Vendor.Qwen, Vendor.SiliconFlow, Vendor.OpenRouter, Vendor.DeepSeek)) {
            val off = mock(chat)
            client(VendorProvider("p",vendor,off,"key")).generate { user("hi"); reasoning = AiReasoning.None }
            assertContains(off.body().toString(), if (vendor == Vendor.DeepSeek) "disabled" else "false")
            assertFalse("reasoning_effort" in off.body())
            val on = mock(chat)
            client(VendorProvider("p",vendor,on,"key")).generate {
                user("hi"); reasoning = AiReasoning.High; reasoningBudgetTokens = 8192
            }
            when (vendor) {
                Vendor.DeepSeek -> assertEquals(JsonPrimitive("high"), on.body()["reasoning_effort"])
                Vendor.OpenRouter -> assertEquals(JsonPrimitive(8192), on.body().getValue("reasoning").jsonObject["max_tokens"])
                else -> assertEquals(JsonPrimitive(8192), on.body()["thinking_budget"])
            }
        }
    }

    @Test fun ollamaNonStreaming() = runTest {
        val http = mock("""{"done":true,"message":{"role":"assistant","content":"ok"},"eval_count":7,"prompt_eval_count":9}""")
        val result = client(OllamaProvider("p",http)).generate { user("hi"); reasoning = AiReasoning.None; maxOutputTokens = 20 }
        assertEquals("ok",result.text)
        assertEquals(JsonPrimitive(false),http.body()["think"])
        assertEquals(JsonPrimitive(20),http.body().getValue("options").jsonObject["num_predict"])
        assertEquals("16", result.usage.totalTokens.toString())
    }

    @Test fun hostedClaudeUsesVendorVersions() = runTest {
        val message = """{"id":"a","type":"message","role":"assistant","model":"m","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}"""
        val aws = mock(message)
        val vertex = mock(message)
        client(BedrockProvider("p",aws,"us-east-1",SigV4.Credentials("demo","secret"),converse = false))
            .generate { user("hi") }
        client(VertexProvider("p",vertex,"project","us-central1","token",anthropic = true))
            .generate { user("hi") }
        assertEquals(JsonPrimitive("bedrock-2023-05-31"), aws.body()["anthropic_version"])
        assertFalse("stream" in aws.body())
        assertEquals(JsonPrimitive("vertex-2023-10-16"), vertex.body()["anthropic_version"])
        assertContains(vertex.recorded.single().url, "/publishers/anthropic/models/m:rawPredict")
        for (http in listOf(aws,vertex)) assertFalse("model" in http.body())
    }

    @Test fun dashScopeEditSendsImageBeforePrompt() = runTest {
        val http = mock("""{"output":{"results":[{"url":"https://cdn.example/image.png"}]}}""")
        val ai = client(VendorProvider("p",Vendor.Qwen,http,"key"))
        val file = neton.ai.provider.GeneratedFile(byteArrayOf(1,2),"image/png")
        ai.generateImage(ImageRequest(model,"draw",size = "1024x1024", images = listOf(file)))
        val body = http.body()
        val parts = body.getValue("input").jsonObject.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals(JsonPrimitive("data:image/png;base64,AQI="), parts.first().jsonObject["image"])
        assertEquals(JsonPrimitive("draw"), parts.last().jsonObject["text"])
        assertEquals(JsonPrimitive("1024*1024"), body.getValue("parameters").jsonObject["size"])
    }

    @Test fun malformedImageDoesNotResubmit() = runTest {
        val http = mock("""{"data":[]}""")
        val ai = client(VendorProvider("p",Vendor.Doubao,http,"key"))
        assertFailsWith<AiException> { ai.generateImage(ImageRequest(model,"draw")) }
        assertEquals(1,http.recorded.size)
    }

    @Test fun invalidCacheResourcesAndReservedHeaders() = runTest {
        assertFailsWith<IllegalArgumentException> { PromptCache.Gemini("https://test") }
        assertFailsWith<IllegalArgumentException> { PromptCache.OpenAI("key","2h") }
        val http = mock(verdict)
        assertFailsWith<IllegalArgumentException> {
            open(http).moderate(ModerationRequest(model,listOf(ModerationInput.Text("test")),mapOf("AUTHORIZATION" to "other")))
        }
        assertTrue(http.recorded.isEmpty())
    }
}
