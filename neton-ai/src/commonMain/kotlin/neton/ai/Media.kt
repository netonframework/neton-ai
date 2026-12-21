package neton.ai

import kotlinx.serialization.json.*
import neton.ai.protocol.usage.UsageCompleteness
import kotlinx.serialization.json.JsonObject
import neton.ai.provider.GeneratedFile

/** Remote URLs may expire. No implicit download or credential forwarding. */
@neton.ai.ExperimentalNetonAiApi
sealed interface MediaOutput {
    class File(val file: GeneratedFile) : MediaOutput
    class Url(val url: String) : MediaOutput {
        init { require(url.startsWith("https://") && url.length > 8 && url.none { it.isWhitespace() }) }
        override fun toString() = "Url([redacted])"
    }
}

@neton.ai.ExperimentalNetonAiApi
enum class UsageSource { UNKNOWN, OBSERVED, REPORTED, ESTIMATED }

/** Observed outputs and reported usage only. Never substitute requested duration. */
@neton.ai.ExperimentalNetonAiApi
data class MediaUsage(
    val tokens: AiUsage = AiUsage.UNKNOWN,
    val images: Int? = null,
    val videos: Int? = null,
    val videoSeconds: Double? = null,
    val audioSeconds: Double? = null,
    val inputVideoSeconds: Double? = null,
    val searchRequests: Long? = null,
    val toolCalls: Long? = null,
    val requestId: String? = null,
    val serviceTier: String? = null,
    val size: String? = null,
    val quality: String? = null,
    val raw: JsonObject? = tokens.raw,
    val source: UsageSource = if (raw != null || videoSeconds != null) UsageSource.REPORTED
        else if (images != null || videos != null) UsageSource.OBSERVED else UsageSource.UNKNOWN,
) {
    override fun toString() = "MediaUsage(images=$images, videos=$videos, videoSeconds=$videoSeconds)"
    companion object {
        internal fun reported(obj: JsonObject, seconds: Double?, done: Boolean): MediaUsage {
            val raw = obj["usage"] as? JsonObject
            fun JsonObject?.count(key: String) = (this?.get(key) as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
            fun JsonObject?.time(key: String) = (this?.get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
            fun text(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
            val input = raw.count("input_tokens") ?: raw.count("prompt_tokens")
            val output = raw.count("output_tokens") ?: raw.count("completion_tokens")
            val i = (raw?.get("input_tokens_details") ?: raw?.get("prompt_tokens_details")) as? JsonObject
            val o = (raw?.get("output_tokens_details") ?: raw?.get("completion_tokens_details")) as? JsonObject
            val tokens = AiUsage(input, AiUsage.InputDetails(cacheReadTokens = i.count("cached_tokens"),
                cacheWriteTokens = i.count("cache_write_tokens")), output, AiUsage.OutputDetails(reasoningTokens = o.count("reasoning_tokens")),
                when {
                    input == null && output == null -> UsageCompleteness.UNKNOWN
                    done && input != null && output != null -> UsageCompleteness.COMPLETE
                    else -> UsageCompleteness.PARTIAL
                }, raw, i.count("audio_tokens"), o.count("audio_tokens"), i.count("image_tokens"))
            return MediaUsage(tokens, videos = if (done) 1 else null, videoSeconds = seconds,
                audioSeconds = raw.time("audio_seconds"), inputVideoSeconds = raw.time("input_video_seconds"),
                searchRequests = raw.count("search_requests"), toolCalls = raw.count("tool_calls"),
                requestId = text("request_id"), serviceTier = text("service_tier"), size = text("size"), quality = text("quality"))
        }
    }
}

@neton.ai.ExperimentalNetonAiApi
class VideoRequest(
    val model: AiModelId,
    val prompt: String,
    val image: GeneratedFile? = null,
    val duration: Int? = null,
    val size: String? = null,
    val aspectRatio: String? = null,
    val fps: Int? = null,
    val seed: Long? = null,
    val providerOptions: Map<String, JsonObject> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val images: List<VideoImage> = emptyList(),
) {
    init {
        require(prompt.isNotBlank() || image != null || images.isNotEmpty())
        require(image == null || images.isEmpty())
        images.field()
        require(duration == null || duration > 0)
        require(fps == null || fps > 0)
        require(size == null || aspectRatio == null)
    }
}

@neton.ai.ExperimentalNetonAiApi
enum class VideoStatus(val terminal: Boolean) {
    Queued(false), Running(false), Succeeded(true), Failed(true), Cancelled(true)
}

@neton.ai.ExperimentalNetonAiApi
data class VideoHandle(val model: AiModelId, val id: String, val protocol: String = "openai") {
    init {
        if (protocol == "video_vertex" || protocol == "video_gemini") {
            neton.ai.adapter.video.VideoWire(protocol,model.modelName).id(buildJsonObject { put("name", id) })
        } else require(Regex("[A-Za-z0-9_-]{1,256}").matches(id))
    }
}

@neton.ai.ExperimentalNetonAiApi
class VideoJob(
    val handle: VideoHandle,
    val status: VideoStatus,
    val progress: Int? = null,
    val outputs: List<MediaOutput> = emptyList(),
    val usage: MediaUsage = MediaUsage(),
    val errorCode: String? = null,
    val expiresAtEpochSeconds: Long? = null,
) {
    init { require(progress == null || progress in 0..100) }
}

/** Poll failures retain the last known handle. Retry the read, never the submission. */
@neton.ai.ExperimentalNetonAiApi
class VideoPollingException(val latest: VideoJob, cause: AiException) :
    RuntimeException("Video polling failed", cause)

/** Returns the last snapshot on local timeout. Only explicit cancel changes the remote job. */
@neton.ai.ExperimentalNetonAiApi
interface AiVideoModel : AiTaskModel<VideoRequest, VideoHandle, VideoJob> {
    val model: AiModelId
    val supportsCancel: Boolean get() = false
    val capabilities: VideoCapabilities get() = VideoCapabilities(cancel = supportsCancel)
    override fun handleOf(snapshot: VideoJob): VideoHandle = snapshot.handle.also { require(it.model == model) }
    override fun terminal(snapshot: VideoJob) = snapshot.status.terminal
    override fun pollingFailure(latest: VideoJob, cause: AiException) = VideoPollingException(latest, cause)
    fun content(handle: VideoHandle, headers: Map<String, String> = emptyMap()): kotlinx.coroutines.flow.Flow<ByteArray> =
        throw UnsupportedOperationException("remote video content unavailable")
    suspend fun remix(handle: VideoHandle, prompt: String, headers: Map<String,String> = emptyMap()): VideoJob =
        throw UnsupportedOperationException("remix unavailable")
    suspend fun extend(handle: VideoHandle, request: VideoRequest): VideoJob =
        throw UnsupportedOperationException("extension unavailable")
}
