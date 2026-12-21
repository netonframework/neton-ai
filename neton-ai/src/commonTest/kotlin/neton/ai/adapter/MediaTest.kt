package neton.ai.adapter

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import neton.ai.*
import neton.ai.provider.GeneratedFile
import neton.ai.testkit.bodyText
import neton.ai.testkit.jsonResponse
import neton.http.client.HttpClientMethod.*
import neton.http.client.HttpClientStreamChunk
import neton.http.testkit.ScriptedHttpClient
import kotlin.test.*

class MediaTest {
    private val base = "https://media.example/v1"
    private val model = AiModelId("demo", "media")
    private val file = GeneratedFile(byteArrayOf(0, -1, 5), "image/png")
    private val handle = VideoHandle(model, "vid_1")
    private val queued = """{"id":"vid_1","status":"queued"}"""

    private fun client(http: ScriptedHttpClient, cancel: Boolean = false) = AiClient.create {
        httpClient = http
        providers {
            openAiCompatible("demo") {
                baseUrl = base
                apiKey = "test"
                videoCancellation = cancel
            }
        }
        routing { defaultModel = "demo:media" }
    }

    @Test
    fun editsPreserveOutputOrderAndUsage() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/images/edits") {
            val form = it.bodyText()!!
            assertEquals(2, form.split("name=\"image[]\"").size - 1)
            assertContains(form, "name=\"mask\"")
            assertContains(form, "name=\"quality\"\r\n\r\nhigh")
            jsonResponse(200, """{"data":[{"url":"https://cdn.example/a?secret"},{"b64_json":"AQI="}],"usage":{"input_tokens":5,"output_tokens":12}}""")
        }
        val result = client(http).generateImage(ImageRequest(model, "edit", n = 2, images = listOf(file, file), mask = file, quality = "high"))
        assertIs<MediaOutput.Url>(result.outputs.first())
        assertFalse(result.outputs.toString().contains("secret"))
        assertContentEquals(byteArrayOf(1, 2), result.image.bytes)
        assertEquals(17L, result.usage.totalTokens)
        assertEquals(2, result.mediaUsage.images)
        assertEquals(1, http.recorded.size)
    }

    @Test
    fun urlOnlyAndBatchCap() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/images/generations") {
            assertContains(it.bodyText()!!, "\"n\":1")
            jsonResponse(200, """{"data":[{"url":"https://cdn.example/out"}]}""")
        }
        val result = client(http).generateImage(ImageRequest(AiModelId("demo", "dall-e-3"), "test", 2, maxImagesPerCall = 4))
        assertEquals(2, http.recorded.size)
        assertEquals(2, result.outputs.size)
        assertTrue(result.images.isEmpty())
        assertNull(result.usage.totalTokens)
    }

    @Test
    fun invalidRequestsNeverSubmit() = runTest {
        val http = ScriptedHttpClient()
        val ai = client(http)
        assertFailsWith<IllegalArgumentException> { ai.generateImage(ImageRequest(model, "x", mask = file)) }
        assertFailsWith<IllegalArgumentException> { ai.generateImage(ImageRequest(model, "x", 0)) }
        assertFailsWith<IllegalArgumentException> { ai.generateVideo(VideoRequest(model, "x"), 0) }
        assertFailsWith<IllegalArgumentException> { VideoHandle(model, "../other") }
        assertFailsWith<IllegalArgumentException> { ai.videoModel(model).poll(VideoHandle(AiModelId("demo", "other"), "id")) }
        assertFailsWith<UnsupportedOperationException> { ai.videoModel(model).cancel(handle) }
        assertTrue(http.recorded.isEmpty())
    }

    @Test
    fun submitPollAndDownload() = runTest {
        var polls = 0
        val http = ScriptedHttpClient().on(Post, "$base/videos") {
            assertContains(it.bodyText()!!, "name=\"input_reference\"")
            assertContains(it.bodyText()!!, "name=\"seconds\"\r\n\r\n8")
            jsonResponse(202, queued)
        }.onStream(Get, "$base/videos/vid_1/content") {
            listOf(HttpClientStreamChunk.Bytes(byteArrayOf(0, -1)), HttpClientStreamChunk.Bytes(byteArrayOf(1)),
                HttpClientStreamChunk.End(neton.core.http.HttpHeaders.of()))
        }.on(Get, "$base/videos/vid_1") {
            assertNull(it.body)
            jsonResponse(200, if (++polls == 1) """{"id":"vid_1","status":"in_progress","progress":40}"""
                else """{"id":"vid_1","status":"completed","seconds":"4","usage":{"input_tokens":3,"output_tokens":7}}""")
        }
        val ai = client(http)
        val job = ai.generateVideo(VideoRequest(model, "animate", file, duration = 8), 10, 100)
        assertEquals(VideoStatus.Succeeded, job.status)
        assertEquals(4.0, job.usage.videoSeconds)
        assertEquals(10L, job.usage.tokens.totalTokens)
        assertEquals(1, job.usage.videos)
        assertEquals(2, polls)
        val chunks = ai.videoModel(model).content(job.handle).toList()
        assertContentEquals(byteArrayOf(0, -1, 1), chunks.first() + chunks.last())
        assertEquals(4, http.recorded.size)
    }

    @Test
    fun timeoutResumesWithoutResubmitting() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/videos") { jsonResponse(202, queued) }
            .on(Get, "$base/videos/vid_1") { jsonResponse(200, """{"id":"vid_1","status":"failed","error":{"code":"blocked","message":"secret"}}""") }
        val ai = client(http)
        val job = ai.generateVideo(VideoRequest(model, "test", duration = 4), 100, 5)
        assertEquals(handle, job.handle)
        assertNull(job.usage.videoSeconds)
        val failed = ai.videoModel(model).await(job, 1)
        assertEquals(VideoStatus.Failed, failed.status)
        assertEquals("blocked", failed.errorCode)
        assertSame(failed, ai.videoModel(model).await(failed))
        assertEquals(2, http.recorded.size)
    }

    @Test
    fun remoteCancelIsExplicit() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/videos/vid_1/cancel") {
            jsonResponse(200, """{"id":"vid_1","status":"cancelled"}""")
        }
        val video = client(http, true).videoModel(model)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { video.await(VideoJob(handle, VideoStatus.Queued)) }
        waiting.cancelAndJoin()
        assertTrue(http.recorded.isEmpty())
        assertEquals(VideoStatus.Cancelled, video.cancel(handle).status)
    }

    @Test
    fun noImplicitRetryAndWrongJobRejected() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/videos") { jsonResponse(503, "{}") }
            .on(Get, "$base/videos/vid_1") { jsonResponse(200, """{"id":"other","status":"completed"}""") }
        val ai = client(http)
        assertFailsWith<AiException> { ai.generateVideo(VideoRequest(model, "test")) }
        assertFailsWith<AiException> { ai.videoModel(model).poll(handle) }
        assertEquals(2, http.recorded.size)
    }

    @Test
    fun resumeAfterPollingError() = runTest {
        var first = true
        val http = ScriptedHttpClient().on(Post, "$base/videos") { jsonResponse(202, queued) }
            .on(Get, "$base/videos/vid_1") {
                if (first) {
                    first = false
                    jsonResponse(503, "{}")
                } else jsonResponse(200, """{"id":"vid_1","status":"completed","url":"https://cdn.example/a"}""")
            }
        val ai = client(http)
        val error = assertFailsWith<VideoPollingException> { ai.generateVideo(VideoRequest(model, "x"), 1) }
        assertEquals(handle, error.latest.handle)
        val resumed = ai.videoModel(model).await(error.latest, 1)
        assertEquals(VideoStatus.Succeeded, resumed.status)
        assertNull(resumed.usage.videoSeconds)
        assertIs<MediaOutput.Url>(resumed.outputs.single())
        assertEquals(1, http.recorded.count { it.method == Post })
    }

    @Test
    fun imageSubmissionIsSingleAttemptByDefault() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/images/generations") { jsonResponse(503, "{}") }
        val ai = client(http)
        assertFalse(ai.imageModel(AiModelId("demo", "dall-e-3")).supportsEditing)
        val request = ImageRequest(model, "secret", headers = mapOf("custom" to "secret"))
        assertFalse(request.toString().contains("secret"))
        assertFailsWith<AiException> { ai.generateImage(request) }
        assertEquals(1, http.recorded.size)
    }

    @Test
    fun batchesRespectConcurrencyAndReportMissingImages() = runTest {
        var active = 0
        var peak = 0
        val http = ScriptedHttpClient().on(Post, "$base/images/generations") {
            peak = maxOf(peak, ++active)
            delay(1)
            active--
            jsonResponse(200, """{"data":[{"b64_json":"AQI="}],"usage":{"output_tokens":2}}""")
        }
        val result = client(http).generateImage(ImageRequest(model, "x", n = 7, maxImagesPerCall = 2, maxParallelCalls = 2))
        assertEquals(2, peak)
        assertEquals(4, result.mediaUsage.images)
        assertEquals(8L, result.usage.outputTokens)
        assertEquals("n", result.warnings.single().feature)
    }

    @Test
    fun truncatedContentDoesNotCompleteSuccessfully() = runTest {
        val http = ScriptedHttpClient().onStream(Get, "$base/videos/vid_1/content") {
            listOf(HttpClientStreamChunk.Bytes(byteArrayOf(1)))
        }
        assertFailsWith<AiException> { client(http).videoModel(model).content(handle).toList() }
    }
}
