package neton.ai

import neton.ai.provider.GeneratedFile
import kotlin.io.encoding.Base64

@neton.ai.ExperimentalNetonAiApi
sealed interface MediaSource {
    class Url(val url: String) : MediaSource {
        init { require(url.startsWith("https://") && url.length > 8 && url.none { it.isWhitespace() }) }
    }
    class Bytes(val file: GeneratedFile) : MediaSource {
        constructor(bytes: ByteArray, mediaType: String) : this(GeneratedFile(bytes, mediaType))
        init { require(file.bytes.isNotEmpty() && file.mediaType.isNotBlank()) }
    }
    class FileId(val id: String) : MediaSource {
        init { require(id.matches(Regex("[A-Za-z0-9_-]{1,256}"))) }
    }
}

@neton.ai.ExperimentalNetonAiApi
enum class VideoImageRole { FIRST_FRAME, LAST_FRAME, KEY_FRAME, REFERENCE, SUBJECT }

@neton.ai.ExperimentalNetonAiApi
class VideoImage(val role: VideoImageRole, val source: MediaSource)

internal fun MediaSource.imageValue(): String = when (this) {
    is MediaSource.Bytes -> {
        require(file.mediaType in setOf("image/png", "image/jpeg", "image/webp"))
        "data:${file.mediaType};base64," + Base64.encode(file.bytes)
    }
    is MediaSource.Url -> url
    is MediaSource.FileId -> throw IllegalArgumentException("provider does not accept file identifiers")
}

internal fun List<VideoImage>.field(): String? {
    if (isEmpty()) return null
    require(size <= 9)
    return when {
        all { it.role == VideoImageRole.REFERENCE } -> "reference_images"
        all { it.role == VideoImageRole.SUBJECT } -> "subjects"
        size >= 2 && all { it.role == VideoImageRole.KEY_FRAME } -> "keyframes"
        size == 1 && first().role == VideoImageRole.FIRST_FRAME -> "input_reference"
        map { it.role } == listOf(VideoImageRole.FIRST_FRAME, VideoImageRole.LAST_FRAME) -> "keyframes"
        else -> throw IllegalArgumentException("incompatible video image roles")
    }
}

@neton.ai.ExperimentalNetonAiApi
class VideoRequestBuilder internal constructor(private val model: AiModelId) {
    var prompt: String = ""
    var duration: Int? = null
    var size: String? = null
    var aspectRatio: String? = null
    var seed: Long? = null
    var providerOptions: Map<String,kotlinx.serialization.json.JsonObject> = emptyMap()
    private val inputs = mutableListOf<VideoImage>()
    fun firstFrame(source: MediaSource) { inputs += VideoImage(VideoImageRole.FIRST_FRAME, source) }
    fun lastFrame(source: MediaSource) { inputs += VideoImage(VideoImageRole.LAST_FRAME, source) }
    fun keyframes(vararg sources: MediaSource) { sources.forEach { inputs += VideoImage(VideoImageRole.KEY_FRAME, it) } }
    fun referenceImages(vararg sources: MediaSource) { sources.forEach { inputs += VideoImage(VideoImageRole.REFERENCE, it) } }
    internal fun build() = VideoRequest(model, prompt, duration = duration, size = size, aspectRatio = aspectRatio,
        seed = seed, providerOptions = providerOptions, images = inputs.toList())
}

@neton.ai.ExperimentalNetonAiApi
fun videoRequest(model: AiModelId, block: VideoRequestBuilder.() -> Unit): VideoRequest =
    VideoRequestBuilder(model).apply(block).build()

@neton.ai.ExperimentalNetonAiApi
suspend fun AiClient.generateVideo(model: AiModelId, block: VideoRequestBuilder.() -> Unit): VideoJob =
    generateVideo(videoRequest(model, block))

/** Compose generation steps without downloading a provider URL. */
@neton.ai.ExperimentalNetonAiApi
fun MediaOutput.asSource(): MediaSource = when (this) {
    is MediaOutput.File -> MediaSource.Bytes(file)
    is MediaOutput.Url -> MediaSource.Url(url)
}

/** Multipart image edits require bytes. Remote sources must be resolved by the caller. */
@neton.ai.ExperimentalNetonAiApi
fun ImageRequest.withSources(sources: List<MediaSource>, maskSource: MediaSource? = null): ImageRequest {
    require(images.isEmpty() && mask == null && sources.isNotEmpty())
    fun file(source: MediaSource) = requireNotNull((source as? MediaSource.Bytes)?.file)
    return copy(images = sources.map(::file), mask = maskSource?.let(::file))
}
