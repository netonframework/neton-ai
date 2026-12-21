package neton.ai.adapter.openaicompatible

import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import neton.ai.*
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
    private val extension: Boolean,
) : AiVideoModel {
    override val model = AiModelId(api.provider, name)

    override val capabilities = neton.ai.adapter.video.VideoProtocol.OpenAI.capabilities.copy(cancel = supportsCancel, extend = extension)

    override suspend fun remix(handle: VideoHandle, prompt: String, headers: Map<String,String>): VideoJob {
        require(prompt.isNotBlank())
        val body = HttpClientBody.Json(buildJsonObject { put("prompt", prompt) }.toString())
        return decode(api.post(path(handle) + "/remix", body, headers, name).body)
    }

    override suspend fun extend(handle: VideoHandle, request: VideoRequest): VideoJob {
        if (!extension) return super.extend(handle, request)
        return send(request, path(handle) + "/extend")
    }

    override suspend fun submit(request: VideoRequest) = send(request, "/videos")

    private suspend fun send(request: VideoRequest, endpoint: String): VideoJob {
        require(request.model == model)
        capabilities.validate(request)
        val field = request.images.field()
        val files = mutableListOf<Pair<String,GeneratedFile>>()
        request.image?.let { files += "input_reference" to it }
        val fields = buildJsonObject {
            request.providerOptions[api.provider]?.forEach { (key, value) ->
                if (key !in setOf("input_reference","keyframes","images","reference_images","image","image_tail")) put(key, value)
            }
            if (field != null) {
                val sources = request.images.map { it.source }
                when {
                    sources.all { it is MediaSource.Bytes } -> sources.forEach { files += field to (it as MediaSource.Bytes).file }
                    field == "input_reference" && sources.single() is MediaSource.FileId ->
                        put("input_reference", (sources.single() as MediaSource.FileId).id)
                    field == "input_reference" -> put(field, sources.single().imageValue())
                    else -> throw IllegalArgumentException("multi-image multipart requires files")
                }
            }
            put("model", name)
            put("prompt", request.prompt)
            request.duration?.let { put("seconds", it) }
            request.size?.let { put("size", it) }
            request.aspectRatio?.let { put("aspect_ratio", it) }
            request.seed?.let { put("seed", it) }
            request.fps?.let { put("fps", it) }
        }
        val body = mediaForm(fields, files)
        return decode(api.post(endpoint, body, request.headers, name).body)
    }

    private fun path(handle: VideoHandle): String {
        require(handle.model == model && handle.protocol == "openai")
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

    private fun decode(body: String, expected: VideoHandle? = null) =
        OpenAiVideoWire.decode(model, api.json(body), expected)
}

/** Low-level passthrough for hosts which own the transport and persist the operation ID. */
@neton.ai.ExperimentalNetonAiApi
object OpenAiVideoWire {
    fun request(url: String, headers: neton.core.http.HttpHeaders, body: HttpClientBody,
                parentId: String? = null): neton.http.client.HttpClientRequest {
        val endpoint = if (parentId == null) url else {
            require(parentId.matches(Regex("[A-Za-z0-9_-]{1,256}")))
            "$url/$parentId/remix"
        }
        return neton.http.client.HttpClientRequest(neton.http.client.HttpClientMethod.Post, endpoint, headers, body)
    }

    fun decode(model: AiModelId, obj: JsonObject, expected: VideoHandle? = null): VideoJob {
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
        val seconds = (raw?.get("video_seconds") ?: if (done) obj["seconds"] else null) as? JsonPrimitive
        val duration = seconds?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
        val url = if (done) obj.string("url") ?: obj.string("video_url") else null
        val code = (obj["error"] as? JsonObject)?.string("code")?.takeIf { Regex("[A-Za-z0-9_.-]{1,100}").matches(it) }
        return VideoJob(handle, status, progress, listOfNotNull(url?.let(::remoteUrl)),
            MediaUsage.reported(obj, duration, done), code, (obj["expires_at"] as? JsonPrimitive)?.longOrNull)
    }
}
