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

/** Called explicitly by a host. The host owns http and persists all three handle fields. */
internal suspend fun animateFrames(
    http: neton.http.client.HttpClient,
    baseUrl: String,
    key: String,
    first: MediaOutput,
    last: MediaOutput,
    save: suspend (VideoHandle) -> Unit,
): VideoJob {
    val ai = AiClient.create {
        provider(neton.ai.adapter.video.VideoProvider("clips", neton.ai.adapter.video.VideoProtocol.Vidu,
            http, baseUrl, key))
        routing { defaultModel = "clips:viduq2" }
    }
    try {
        val id = AiModelId.parse("clips:viduq2")
        val video = ai.videoModel(id)
        val request = videoRequest(id) {
            prompt = "Slow transition"
            firstFrame(first.asSource())
            lastFrame(last.asSource())
            duration = 5
        }
        video.capabilities.validate(request)
        val job = video.submit(request)
        save(job.handle)
        return video.await(job)
    } finally {
        ai.close()
    }
}
