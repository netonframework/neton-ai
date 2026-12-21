package neton.ai

/** null means unknown. Protocol ceilings can be narrowed for a particular deployment. */
@neton.ai.ExperimentalNetonAiApi
data class VideoCapabilities(
    val textToVideo: Boolean? = null,
    val imageToVideo: Boolean? = null,
    val maxKeyframes: Int? = null,
    val maxReferences: Int? = null,
    val durations: Set<Int>? = null,
    val audio: Boolean? = null,
    val cancel: Boolean = false,
    val remix: Boolean = false,
    val extend: Boolean = false,
    val content: Boolean = false,
) {
    internal fun restrict(limit: VideoCapabilities?): VideoCapabilities {
        if (limit == null) return this
        fun cap(a: Int?, b: Int?) = listOfNotNull(a,b).minOrNull()
        return copy(
            textToVideo = limit.textToVideo ?: textToVideo,
            imageToVideo = limit.imageToVideo ?: imageToVideo,
            maxKeyframes = cap(maxKeyframes, limit.maxKeyframes),
            maxReferences = cap(maxReferences, limit.maxReferences),
            durations = durations?.let { full -> limit.durations?.let { full.intersect(it) } ?: full } ?: limit.durations,
            audio = limit.audio ?: audio,
        )
    }

    fun validate(request: VideoRequest) {
        if (request.duration != null && durations != null) require(request.duration in durations)
        val count = request.images.size
        when (request.images.field()) {
            "subjects" -> throw IllegalArgumentException("subject input unavailable")
            "reference_images" -> require(maxReferences == null || count <= maxReferences)
            "keyframes" -> require(maxKeyframes == null || count <= maxKeyframes)
            else -> if (request.image == null && count == 0) require(textToVideo != false)
        }
        if (request.image != null || count != 0) require(imageToVideo != false)
    }
}
