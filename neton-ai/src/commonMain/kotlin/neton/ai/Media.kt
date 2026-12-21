package neton.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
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

/** Observed outputs and reported usage only. Never substitute requested duration. */
@neton.ai.ExperimentalNetonAiApi
data class MediaUsage(
    val tokens: AiUsage = AiUsage.UNKNOWN,
    val images: Int? = null,
    val videos: Int? = null,
    val videoSeconds: Double? = null,
)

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
) {
    init {
        require(prompt.isNotBlank() || image != null)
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
data class VideoHandle(val model: AiModelId, val id: String) {
    init { require(Regex("[A-Za-z0-9_-]{1,256}").matches(id)) }
}

@neton.ai.ExperimentalNetonAiApi
class VideoJob(
    val handle: VideoHandle,
    val status: VideoStatus,
    val progress: Int? = null,
    val outputs: List<MediaOutput> = emptyList(),
    val usage: MediaUsage = MediaUsage(),
    val errorCode: String? = null,
) {
    init { require(progress == null || progress in 0..100) }
}

/** Poll failures retain the last known handle. Retry the read, never the submission. */
@neton.ai.ExperimentalNetonAiApi
class VideoPollingException(val latest: VideoJob, cause: AiException) :
    RuntimeException("Video polling failed", cause)

/** Returns the last snapshot on local timeout. Only explicit cancel changes the remote job. */
@neton.ai.ExperimentalNetonAiApi
interface AiVideoModel {
    val model: AiModelId
    val supportsCancel: Boolean get() = false
    suspend fun submit(request: VideoRequest): VideoJob
    suspend fun poll(handle: VideoHandle, headers: Map<String, String> = emptyMap()): VideoJob
    fun content(handle: VideoHandle, headers: Map<String, String> = emptyMap()): kotlinx.coroutines.flow.Flow<ByteArray> =
        throw UnsupportedOperationException("remote video content unavailable")
    suspend fun cancel(handle: VideoHandle, headers: Map<String, String> = emptyMap()): VideoJob =
        throw UnsupportedOperationException("remote video cancellation unavailable")

    suspend fun await(
        job: VideoJob,
        pollIntervalMillis: Long = 5000,
        timeoutMillis: Long = 600000,
        headers: Map<String, String> = emptyMap(),
    ): VideoJob {
        require(job.handle.model == model && pollIntervalMillis > 0 && timeoutMillis > 0)
        var latest = job
        withTimeoutOrNull(timeoutMillis) {
            while (!latest.status.terminal) {
                delay(pollIntervalMillis)
                latest = try {
                    poll(job.handle, headers).also { check(it.handle == job.handle) }
                } catch (e: AiException) {
                    throw VideoPollingException(latest, e)
                }
            }
        }
        return latest
    }
}
