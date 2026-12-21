package neton.ai.adapter.video

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import neton.ai.*
import neton.ai.adapter.openaicompatible.OpenAiCompatibleProvider
import neton.ai.protocol.transport.google.GoogleAccessTokens
import neton.ai.provider.AiProvider
import neton.ai.provider.GeneratedFile
import neton.http.client.*

@neton.ai.ExperimentalNetonAiApi
enum class VideoProtocol(val code: String, val capabilities: VideoCapabilities) {
    OpenAI("openai", VideoCapabilities(imageToVideo = true, textToVideo = true, remix = true, content = true)),
    Ali("video_ali", VideoCapabilities(true, true, 2, 9)),
    Doubao("video_doubao", VideoCapabilities(true, true, 2, 9)),
    Kling("video_kling", VideoCapabilities(true, true, 2, 0)),
    Vidu("video_vidu", VideoCapabilities(true, true, 2, 7)),
    Gemini("video_gemini", VideoCapabilities(true, true, 2, 3)),
    Vertex("video_vertex", VideoCapabilities(true, true, 2, 3)),
    Hailuo("video_hailuo", VideoCapabilities(true, true, 2, 0)),
    Jimeng("video_jimeng", VideoCapabilities(true, true, 9, 9, setOf(5, 10)));

    fun route(image: Boolean) = if (this == Kling && image) "video_kling_image" else code
}

/** Caller owns the HTTP client. Credentials are never copied into handles. */
@neton.ai.ExperimentalNetonAiApi
class VideoProvider(
    override val id: String,
    private val protocol: VideoProtocol,
    private val http: HttpClient,
    baseUrl: String,
    private val key: String,
    private val videoCancellation: Boolean = false,
    private val limits: Map<String, VideoCapabilities> = emptyMap(),
) : AiProvider {
    private val google = if (protocol == VideoProtocol.Vertex) GoogleAccessTokens(http) else null
    private suspend fun credential() = google?.bearer(key) ?: key
    private val base = baseUrl.trimEnd('/')
    init {
        require(id.isNotBlank() && key.isNotBlank())
        require(base.startsWith("https://") && base.none { it in "?#@" || it.isWhitespace() })
        require('|' !in key || protocol == VideoProtocol.Kling || protocol == VideoProtocol.Jimeng)
        if (key.trimStart().startsWith("{")) {
            require(protocol == VideoProtocol.Vertex)
            val tokenUri = Json.parseToJsonElement(key).jsonObject.text("token_uri")
            require(tokenUri == null || tokenUri == GoogleAccessTokens.DEFAULT_TOKEN_URI)
        }
        require(!videoCancellation || protocol == VideoProtocol.OpenAI)
        require(limits.isEmpty() || protocol != VideoProtocol.OpenAI)
        require(limits.values.none { it.cancel || it.remix || it.extend || it.content })
    }

    override fun languageModel(modelId: String): neton.ai.model.AiLanguageModel? = null

    override fun videoModel(modelId: String): AiVideoModel {
        if (protocol == VideoProtocol.OpenAI) return OpenAiCompatibleProvider(id, http, base, key,
            videoCancellation = videoCancellation).videoModel(modelId)
        return NativeModel(AiModelId(id, modelId))
    }

    private inner class NativeModel(override val model: AiModelId) : AiVideoModel {
        override val capabilities = protocol.capabilities.restrict(limits[model.modelName])

        override suspend fun submit(request: VideoRequest): VideoJob {
            require(request.model == model && request.headers.isEmpty())
            protocol.capabilities.validate(request)
            capabilities.validate(request)
            val images = request.image?.let { listOf(VideoImage(VideoImageRole.FIRST_FRAME, MediaSource.Bytes(it))) } ?: request.images
            val route = protocol.route(images.isNotEmpty())
            val wire = VideoWire(route, model.modelName)
            val body = buildJsonObject {
                val allowed = when (protocol) {
                    VideoProtocol.Kling -> setOf("negative_prompt","mode","cfg_scale","static_mask","dynamic_masks","camera_control","external_task_id")
                    VideoProtocol.Jimeng -> setOf("seed")
                    else -> emptySet()
                }
                request.providerOptions[id]?.forEach { (k,v) -> require(k in allowed); put(k,v) }
                put("prompt", request.prompt)
                request.duration?.let { put("seconds", it) }
                request.size?.let { put("size", it) }
                request.aspectRatio?.let { put("aspect_ratio", it) }
                require(request.fps == null)
                request.seed?.let { require(protocol == VideoProtocol.Jimeng); put("seed", it) }
                images.field()?.let { field ->
                    if (field == "input_reference") put(field, images.single().source.imageValue())
                    else putJsonArray(field) { images.forEach { add(it.source.imageValue()) } }
                }
            }
            val prepared = wire.submit(base, credential(), body)
            return guarded {
                val response = http.request(prepared)
                videoStatus(response.statusCode)
                val json = Json.parseToJsonElement(response.body).jsonObject
                VideoJob(VideoHandle(model, wire.id(json), route), VideoStatus.Queued)
            }
        }

        override suspend fun poll(handle: VideoHandle, headers: Map<String,String>): VideoJob {
            require(handle.model == model && headers.isEmpty())
            require(handle.protocol == protocol.code || handle.protocol == protocol.route(true))
            return guarded {
                val result = VideoWire(handle.protocol, model.modelName).poll(http, base, credential(), handle.id)
                val outputs = if (result.status != VideoStatus.Succeeded) emptyList() else listOfNotNull(
                    result.inline?.let { MediaOutput.File(GeneratedFile(it, "video/mp4")) },
                    result.url?.let { MediaOutput.Url(it) })
                VideoJob(handle, result.status, result.progress, outputs, result.usage)
            }
        }
    }

    private suspend fun guarded(call: suspend () -> VideoJob): VideoJob = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: AiException) {
        throw e
    } catch (e: HttpClientException) {
        throw AiException(AiError.Network("video request failed", null))
    } catch (_: Exception) {
        throw AiException(AiError.Unknown("invalid upstream video response", null))
    }
}

internal fun videoStatus(code: Int) {
    if (code in 200..299) return
    val message = "video request failed ($code)"
    throw AiException(when (code) {
        401 -> AiError.Unauthorized(message)
        403 -> AiError.Forbidden(message)
        429 -> AiError.RateLimited(null, message)
        in 400..499 -> AiError.InvalidRequest(message)
        else -> AiError.ServerError(code, message)
    })
}
