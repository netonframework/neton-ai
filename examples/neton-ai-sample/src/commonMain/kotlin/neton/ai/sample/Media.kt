package neton.ai.sample

import neton.ai.*
import neton.ai.provider.GeneratedFile

/** Compile-only example. No paid submissions on sample startup. */
internal suspend fun editImage(ai: AiClient, model: AiModelId, input: GeneratedFile, mask: GeneratedFile): List<MediaOutput> =
    ai.generateImage(ImageRequest(model, "Replace the sky with stars", images = listOf(input), mask = mask)).outputs

internal suspend fun animate(
    ai: AiClient,
    model: AiModelId,
    input: GeneratedFile,
    save: suspend (VideoHandle) -> Unit,
    write: suspend (ByteArray) -> Unit,
): VideoJob {
    val video = ai.videoModel(model)
    val job = video.submit(VideoRequest(model, "Slow aerial pan", image = input, duration = 4))
    save(job.handle)
    val latest = video.await(job)
    if (latest.status == VideoStatus.Succeeded && latest.outputs.isEmpty()) {
        video.content(latest.handle).collect { write(it) }
    }
    return latest
}
