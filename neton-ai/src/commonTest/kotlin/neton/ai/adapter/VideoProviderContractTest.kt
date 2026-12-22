package neton.ai.adapter

import kotlin.test.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import neton.ai.*
import neton.ai.adapter.video.*
import neton.ai.adapter.openaicompatible.OpenAiCompatibleProvider
import neton.ai.protocol.usage.UsageCompleteness
import neton.ai.testkit.bodyText
import neton.ai.testkit.jsonResponse
import neton.http.client.HttpClientMethod.*
import neton.http.testkit.ScriptedHttpClient

/** One fixture per adapter. A new protocol must opt into the shared lifecycle assertions. */
class VideoProviderContractTest {
    @Test fun klingAudioIsExplicitAndValidated() {
        fun send(sound: String) = VideoWire("video_kling","kling-v3").submit(base,"demo",buildJsonObject {
            put("prompt","lake")
            put("sound",sound)
            putJsonArray("voice_list") { addJsonObject { put("voice_id","v1") } }
        })
        val payload = Json.parseToJsonElement(send("on").bodyText()!!).jsonObject
        assertEquals("on",payload["sound"]!!.jsonPrimitive.content)
        assertEquals(1,payload["voice_list"]!!.jsonArray.size)
        assertFailsWith<IllegalArgumentException> { send("off") }
        assertFailsWith<IllegalArgumentException> { send("yes") }
    }

    private val base = "https://video.example"
    private val id = AiModelId("studio", "m")
    private val input = MediaSource.Bytes(byteArrayOf(1), "image/png")
    private val last = MediaSource.Bytes(byteArrayOf(2), "image/jpeg")
    private val remote = "https://cdn.example/v"
    private val vertex = "projects/p/locations/us/publishers/google/models/m/operations/j"

    private class Fixture(val submit: String, val poll: String, val initial: String, val result: String,
                          val postPoll: Boolean = false, val key: String = "test")

    private fun fixture(p: VideoProtocol) = when (p) {
        VideoProtocol.OpenAI -> Fixture("/videos","/videos/j", """{"id":"j","status":"queued"}""",
            """{"id":"j","status":"completed","url":"$remote"}""")
        VideoProtocol.Ali -> Fixture("/api/v1/services/aigc/video-generation/video-synthesis","/api/v1/tasks/j",
            """{"output":{"task_id":"j"}}""", """{"output":{"task_id":"j","task_status":"SUCCEEDED","video_url":"$remote"}}""")
        VideoProtocol.Doubao -> Fixture("/api/v3/contents/generations/tasks","/api/v3/contents/generations/tasks/j",
            """{"id":"j"}""", """{"id":"j","status":"succeeded","content":{"video_url":"$remote"}}""")
        VideoProtocol.Kling -> Fixture("/v1/videos/image2video","/v1/videos/image2video/j",
            """{"data":{"task_id":"j"}}""", """{"data":{"task_id":"j","task_status":"succeed","task_result":{"videos":[{"url":"$remote"}]}}}""",
            key = "fixture|test-secret")
        VideoProtocol.Vidu -> Fixture("/ent/v2/start-end2video","/ent/v2/tasks/j/creations",
            """{"task_id":"j"}""", """{"state":"success","creations":[{"url":"$remote"}]}""")
        VideoProtocol.Gemini -> Fixture("/v1beta/models/m:predictLongRunning","/v1beta/operations/j",
            """{"name":"operations/j"}""", """{"name":"operations/j","done":true,"response":{"generateVideoResponse":{"generatedSamples":[{"video":{"uri":"$remote"}}]}}}""")
        VideoProtocol.Vertex -> Fixture("/publishers/google/models/m:predictLongRunning","/publishers/google/models/m:fetchPredictOperation",
            """{"name":"$vertex"}""", """{"name":"$vertex","done":true,"response":{"videos":[{"bytesBase64Encoded":"AQ=="}]}}""", true)
        VideoProtocol.Hailuo -> Fixture("/v1/video_generation","/v1/query/video_generation?task_id=j",
            """{"task_id":"j"}""", """{"task_id":"j","status":"Success","file_id":"f"}""")
        VideoProtocol.Jimeng -> Fixture("/?Action=CVSync2AsyncSubmitTask&Version=2022-08-31","/?Action=CVSync2AsyncGetResult&Version=2022-08-31",
            """{"data":{"task_id":"j"}}""", """{"code":10000,"data":{"status":"done","video_url":"$remote"}}""",true,"fixture|test-secret")
    }

    private fun contract(protocol: VideoProtocol) = runTest {
        val f = fixture(protocol)
        var submissions = 0
        val http = ScriptedHttpClient().on(Post, base + f.submit) {
            submissions++
            assertFalse(it.bodyText()!!.contains("test-secret"))
            if ('|' in f.key) {
                val auth = assertNotNull(it.headers["Authorization"])
                assertFalse("test-secret" in auth)
                assertTrue(auth.startsWith(if (protocol == VideoProtocol.Kling) "Bearer ey" else "HMAC-SHA256 "))
            }
            jsonResponse(200, f.initial)
        }.on(if (f.postPoll) Post else Get, base + f.poll) {
            jsonResponse(200, f.result)
        }.on(Get, "$base/v1/files/retrieve?file_id=f") {
            jsonResponse(200, """{"file":{"download_url":"$remote"}}""")
        }
        fun provider() = VideoProvider("studio",protocol,http,base,f.key)
        val client = AiClient.create {
            provider(provider())
            routing { defaultModel = "studio:m" }
        }
        val task = client.videoModel(id).submit(videoRequest(id) {
            prompt = "test"
            duration = 5
            firstFrame(input)
            lastFrame(last)
        })
        assertEquals(VideoStatus.Queued, task.status)
        val handle = VideoHandle(id, task.handle.id, task.handle.protocol)
        val restored = provider().videoModel("m")
        val series = restored.watch(VideoJob(handle,VideoStatus.Queued),1).toList()
        assertEquals(listOf(VideoStatus.Queued,VideoStatus.Succeeded), series.map { it.status })
        val done = series.last()
        assertSame(done, restored.await(done))
        assertEquals(1, submissions)
        assertNull(done.usage.videoSeconds)
        assertEquals(1, done.usage.videos)
        val output = done.outputs.single()
        if (protocol == VideoProtocol.Vertex) assertContentEquals(byteArrayOf(1), assertIs<MediaOutput.File>(output).file.bytes)
        else assertEquals(remote,assertIs<MediaOutput.Url>(output).url)
        assertFailsWith<UnsupportedOperationException> { restored.cancel(handle) }
        assertFailsWith<IllegalArgumentException> { restored.poll(handle.copy(model = AiModelId("studio","other"))) }
        client.close()
    }

    @Test fun openai() = contract(VideoProtocol.OpenAI)
    @Test fun ali() = contract(VideoProtocol.Ali)
    @Test fun doubao() = contract(VideoProtocol.Doubao)
    @Test fun kling() = contract(VideoProtocol.Kling)
    @Test fun vidu() = contract(VideoProtocol.Vidu)
    @Test fun gemini() = contract(VideoProtocol.Gemini)
    @Test fun vertex() = contract(VideoProtocol.Vertex)
    @Test fun hailuo() = contract(VideoProtocol.Hailuo)
    @Test fun jimeng() = contract(VideoProtocol.Jimeng)

    @Test fun rejectBeforePosting() = runTest {
        val http = ScriptedHttpClient()
        val video = VideoProvider("studio",VideoProtocol.Kling,http,base,"k").videoModel("m")
        assertFailsWith<IllegalArgumentException> { video.submit(videoRequest(id) { referenceImages(input,last) }) }
        assertFailsWith<IllegalArgumentException> { videoRequest(id) { lastFrame(input) } }
        assertFailsWith<IllegalArgumentException> { video.submit(videoRequest(id) { firstFrame(MediaSource.FileId("f")) }) }
        assertFailsWith<IllegalArgumentException> { video.poll(VideoHandle(id,"j","video_ali")) }
        assertFailsWith<IllegalArgumentException> { VideoHandle(id,"operations/../x","video_gemini") }
        assertFailsWith<IllegalArgumentException> { VideoProvider("studio",VideoProtocol.Ali,http,base,"ak|sk") }
        assertFailsWith<IllegalArgumentException> { VideoProtocol.Jimeng.capabilities.validate(VideoRequest(id,"x",duration=8)) }
        assertTrue(http.recorded.isEmpty())
    }

    @Test fun referencesAndRedactedRateLimit() = runTest {
        val http = ScriptedHttpClient().on(Post,"$base/ent/v2/reference2video") {
            assertContains(it.bodyText()!!,"https://img.example/a")
            jsonResponse(429,"sensitive")
        }
        val video = VideoProvider("studio",VideoProtocol.Vidu,http,base,"k").videoModel("m")
        val failed = assertFailsWith<AiException> {
            video.submit(videoRequest(id) { referenceImages(MediaOutput.Url("https://img.example/a").asSource(),input) })
        }
        assertIs<AiError.RateLimited>(failed.error)
        assertFalse("sensitive" in failed.message.orEmpty())
        assertEquals(1,http.recorded.size)
    }

    @Test fun remixExtendAndObservedUsage() = runTest {
        val http = ScriptedHttpClient().on(Post, "$base/videos/j/remix") {
            assertEquals("""{"prompt":"new"}""",it.bodyText())
            jsonResponse(200,"""{"id":"r","status":"queued"}""")
        }.on(Post, "$base/videos/r/extend") {
            jsonResponse(200,"""{"id":"e","status":"completed","expires_at":120,"usage":{"input_tokens":10,"output_tokens":12,"video_seconds":3.5,"audio_seconds":2,"input_video_seconds":1,"input_tokens_details":{"cached_tokens":4,"audio_tokens":2,"image_tokens":1},"output_tokens_details":{"reasoning_tokens":3,"audio_tokens":1},"tool_calls":2,"search_requests":1}}""")
        }
        val video = OpenAiCompatibleProvider("studio",http,base,"k",videoExtension=true).videoModel("m")
        val remixed = video.remix(VideoHandle(id,"j"),"new")
        val result = video.extend(remixed.handle, VideoRequest(id,"next"))
        assertEquals(120L,result.expiresAtEpochSeconds)
        val usage = result.usage
        assertEquals(UsageSource.REPORTED,usage.source)
        assertEquals(3.5,usage.videoSeconds)
        assertEquals(2.0,usage.audioSeconds)
        assertEquals(1.0,usage.inputVideoSeconds)
        assertEquals(2L,usage.toolCalls)
        assertEquals(1L,usage.searchRequests)
        assertEquals(4L,usage.tokens.inputTokenDetails.cacheReadTokens)
        assertEquals(3L,usage.tokens.outputTokenDetails.reasoningTokens)
        assertEquals(2L,usage.tokens.audioInputTokens)
        assertEquals(1L,usage.tokens.audioOutputTokens)
        assertEquals(1L,usage.tokens.imageTokens)
        assertEquals(UsageCompleteness.COMPLETE,usage.tokens.completeness)
        assertEquals(4L,(usage.tokens + usage.tokens).audioInputTokens)
        assertNotNull(usage.raw)
        assertEquals(UsageSource.UNKNOWN,MediaUsage().source)
    }

    @Test fun modelLimitsOnlyNarrowTheWire() = runTest {
        val http = ScriptedHttpClient()
        val model = VideoProvider("studio",VideoProtocol.Jimeng,http,base,"k",
            limits = mapOf("m" to VideoCapabilities(durations=setOf(5,7),maxKeyframes=2))).videoModel("m")
        assertEquals(setOf(5),model.capabilities.durations)
        assertEquals(9,model.capabilities.maxReferences)
        assertFailsWith<IllegalArgumentException> { model.submit(VideoRequest(id,"test",duration=10)) }
        assertFailsWith<IllegalArgumentException> { model.submit(videoRequest(id) { keyframes(input,last,input) }) }
        assertTrue(http.recorded.isEmpty())
    }

    @Test fun noCredentialJsonAsBearer() = runTest {
        val http = ScriptedHttpClient()
        val credentials = """{"token_uri":"http://example.invalid","private_key":"secret"}"""
        assertFailsWith<IllegalArgumentException> { VideoProvider("studio",VideoProtocol.Vertex,http,base,credentials) }
        assertFailsWith<IllegalArgumentException> { VideoProvider("studio",VideoProtocol.Doubao,http,base,credentials) }
        assertFailsWith<IllegalArgumentException> {
            VideoWire("video_vertex","m").poll(http,base,credentials,vertex)
        }
        assertTrue(http.recorded.isEmpty())
    }

    @Test fun referencesDoNotDownloadAndImageEditsRequireBytes() {
        val source = MediaOutput.Url("https://cdn.example/x?temporary").asSource()
        assertFalse("temporary" in source.toString())
        val edit = ImageRequest(id,"change")
        assertFailsWith<IllegalArgumentException> { edit.withSources(listOf(source)) }
        assertEquals(2,edit.withSources(listOf(input,last)).images.size)
        assertSame(input.file,edit.withSources(listOf(input)).images.single())
    }

    @Test fun pollingFailurePreservesHandleAndDoesNotResubmit() = runTest {
        var reads = 0
        val f = fixture(VideoProtocol.Vidu)
        val http = ScriptedHttpClient().on(Get,base + f.poll) {
            if (++reads == 1) jsonResponse(503,"do not log") else jsonResponse(200,f.result)
        }
        val video = VideoProvider("studio",VideoProtocol.Vidu,http,base,"k").videoModel("m")
        val job = VideoJob(VideoHandle(id,"j","video_vidu"),VideoStatus.Running)
        val err = assertFailsWith<VideoPollingException> { video.await(job,1) }
        assertSame(job,err.latest)
        assertEquals(VideoStatus.Succeeded,video.await(err.latest,1).status)
        assertEquals(2,http.recorded.size)
    }

    @Test fun unknownUsageAndMissingCountsAreNotZero() = runTest {
        val usage = MediaUsage.reported(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"usage":{"output_tokens":7,"input_video_seconds":-1}}""").let { it as kotlinx.serialization.json.JsonObject }, null, true)
        assertEquals(UsageCompleteness.PARTIAL,usage.tokens.completeness)
        assertNull(usage.tokens.totalTokens)
        assertNull(usage.inputVideoSeconds)
        assertNull(usage.videoSeconds)
        assertEquals(UsageSource.OBSERVED,MediaUsage(images=1).source)
    }
}
