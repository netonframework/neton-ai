package neton.ai.adapter.openaicompatible

import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import neton.ai.*
import neton.ai.internal.ModelMapping
import neton.ai.protocol.ir.WireFormat
import neton.ai.protocol.usage.RawUsage
import neton.ai.protocol.usage.Usage
import neton.ai.provider.GeneratedFile
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientStreamChunk

internal fun invalidMedia(): Nothing = throw AiException(AiError.Unknown("invalid media response", null))

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun remoteUrl(url: String) = try { MediaOutput.Url(url) } catch (_: IllegalArgumentException) { invalidMedia() }

internal fun mediaForm(fields: JsonObject, files: List<Pair<String, GeneratedFile>>): HttpClientBody {
    val boundary = "neton-${kotlin.random.Random.nextLong().toULong().toString(16)}"
    val chunks = mutableListOf<ByteArray>()
    fun append(text: String) { chunks.add(text.encodeToByteArray()) }
    for ((key, value) in fields) {
        require(Regex("[a-zA-Z0-9_.-]+").matches(key))
        val text = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
        append("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$text\r\n")
    }
    for ((key, file) in files) {
        require(file.bytes.isNotEmpty() && file.mediaType in setOf("image/png", "image/jpeg", "image/webp"))
        val name = "input.${file.mediaType.substringAfter('/')}"
        append("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"; filename=\"$name\"\r\nContent-Type: ${file.mediaType}\r\n\r\n")
        chunks.add(file.bytes)
        append("\r\n")
    }
    append("--$boundary--\r\n")
    val length = chunks.sumOf { it.size.toLong() }
    require(length <= Int.MAX_VALUE)
    val bytes = ByteArray(length.toInt())
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(bytes, offset)
        offset += chunk.size
    }
    return HttpClientBody.Bytes(bytes, "multipart/form-data; boundary=$boundary")
}

internal class OpenAiVideoModel(
    private val name: String,
    private val api: OpenAiHttp,
    override val supportsCancel: Boolean,
) : AiVideoModel {
    override val model = AiModelId(api.provider, name)

    override suspend fun submit(request: VideoRequest): VideoJob {
        require(request.model == model)
        val fields = buildJsonObject {
            request.providerOptions[api.provider]?.forEach { (key, value) ->
                if (key != "input_reference") put(key, value)
            }
            put("model", name)
            put("prompt", request.prompt)
            request.duration?.let { put("seconds", it) }
            request.size?.let { put("size", it) }
            request.aspectRatio?.let { put("aspect_ratio", it) }
            request.seed?.let { put("seed", it) }
            request.fps?.let { put("fps", it) }
        }
        val body = mediaForm(fields, listOfNotNull(request.image?.let { "input_reference" to it }))
        return decode(api.post("/videos", body, request.headers, name).body)
    }

    private fun path(handle: VideoHandle): String {
        require(handle.model == model)
        return "/videos/${handle.id}"
    }

    override suspend fun poll(handle: VideoHandle, headers: Map<String, String>) =
        decode(api.get(path(handle), headers, name).body, handle)

    override suspend fun cancel(handle: VideoHandle, headers: Map<String, String>): VideoJob {
        if (!supportsCancel) return super.cancel(handle, headers)
        return decode(api.post(path(handle) + "/cancel", HttpClientBody.Json("{}"), headers, name).body, handle)
    }

    override fun content(handle: VideoHandle, headers: Map<String, String>): Flow<ByteArray> = flow {
        var started = false
        var received = false
        var ended = false
        api.content(path(handle) + "/content", headers).catch { error ->
            if (error !is HttpClientException) throw error
            throw AiException(AiError.Network("video content transfer failed", null))
        }.collect { chunk ->
            if (ended || (!started && chunk !is HttpClientStreamChunk.Start)) invalidMedia()
            when (chunk) {
                is HttpClientStreamChunk.Start -> {
                    if (started || chunk.statusCode !in 200..299) invalidMedia()
                    started = true
                }
                is HttpClientStreamChunk.Bytes -> if (chunk.bytes.isNotEmpty()) {
                    received = true
                    emit(chunk.bytes)
                }
                is HttpClientStreamChunk.Text -> invalidMedia()
                is HttpClientStreamChunk.End -> ended = true
            }
        }
        if (!received || !ended) invalidMedia()
    }

    private fun decode(body: String, expected: VideoHandle? = null): VideoJob {
        val obj = api.json(body)
        val handle = try { VideoHandle(model, obj.string("id") ?: invalidMedia()) }
            catch (_: IllegalArgumentException) { invalidMedia() }
        if (expected != null && expected != handle) invalidMedia()
        val status = when (obj.string("status")) {
            "queued", "pending" -> VideoStatus.Queued
            "running", "in_progress" -> VideoStatus.Running
            "completed", "succeeded" -> VideoStatus.Succeeded
            "failed" -> VideoStatus.Failed
            "canceled", "cancelled" -> VideoStatus.Cancelled
            else -> invalidMedia()
        }
        val done = status == VideoStatus.Succeeded
        val progress = (obj["progress"] as? JsonPrimitive)?.intOrNull
        if (progress != null && progress !in 0..100) invalidMedia()
        val raw = obj["usage"] as? JsonObject
        val tokens = ModelMapping.toUsage(raw?.let {
            Usage(inputTokens = (it["input_tokens"] as? JsonPrimitive)?.longOrNull,
                outputTokens = (it["output_tokens"] as? JsonPrimitive)?.longOrNull,
                raw = RawUsage(WireFormat.OPENAI_CHAT, it))
        })
        val seconds = (raw?.get("video_seconds") ?: if (done) obj["seconds"] else null) as? JsonPrimitive
        val duration = seconds?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
        val url = if (done) obj.string("url") ?: obj.string("video_url") else null
        val code = (obj["error"] as? JsonObject)?.string("code")?.takeIf { Regex("[A-Za-z0-9_.-]{1,100}").matches(it) }
        return VideoJob(handle, status, progress, listOfNotNull(url?.let(::remoteUrl)),
            MediaUsage(tokens, videos = if (done) 1 else null, videoSeconds = duration), code)
    }
}
