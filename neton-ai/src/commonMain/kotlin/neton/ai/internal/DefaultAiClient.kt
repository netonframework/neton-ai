package neton.ai.internal

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import neton.ai.*
import neton.ai.model.AiLanguageModel
import neton.ai.model.AiModelMiddleware
import neton.ai.model.withMiddleware
import neton.ai.provider.*
import neton.ai.routing.ModelRouter
import neton.ai.telemetry.AiOperation
import neton.ai.telemetry.AiTelemetryEvent
import neton.ai.usage.AiUsageRecorder

internal class DefaultAiClient(
    private val registry: ProviderRegistry,
    private val router: ModelRouter,
    private val recorder: AiUsageRecorder,
    private val logSink: AiLogSink? = null,
    private val telemetry: TelemetryHub = TelemetryHub.NONE,
) : AiClient {
    private val loop = AgentLoop(registry, router, recorder, logSink, telemetry)

    /** 非文本操作的遥测：开始、结束（带用量）或失败。 */
    private suspend fun <T> traced(op: AiOperation, model: AiModelId, metadata: Map<String, String>, usage: (T) -> AiUsage, block: suspend () -> T): T {
        val ctx = telemetry.context(op, null, metadata)
        return telemetry.operation(ctx, model, end = { r: T, ms -> AiTelemetryEvent.OperationEnd(ctx, ms, usage(r), 0, null) }, block = block)
    }

    override suspend fun generate(request: AiRequest): AiResult = loop.run(request, streaming = false) {}

    override fun stream(request: AiRequest): Flow<AiStreamPart> = channelFlow {
        try {
            val result = loop.run(request, streaming = true) { send(it) }
            send(AiStreamPart.Finish(result))
        } catch (e: AiException) {
            try { send(AiStreamPart.Error(e.error)) } catch (_: ClosedSendChannelException) {}
        }
    }

    override fun languageModel(id: AiModelId): AiLanguageModel =
        registry.get(id.providerId)?.languageModel(id.modelName)
            ?: throw AiException(AiError.ModelNotFound(id.toString(), "language model '$id' is not configured"))

    private fun <T> model(id: AiModelId, kind: String, get: (AiProvider) -> T?): T =
        registry.get(id.providerId)?.let(get)
            ?: throw AiException(AiError.ModelNotFound(id.toString(), "provider '${id.providerId}' has no $kind model '${id.modelName}'"))

    override suspend fun embed(request: EmbeddingRequest): EmbeddingResult =
        traced(AiOperation.Embed, request.model, request.metadata, { it.usage }) { embedUntraced(request) }

    private suspend fun embedUntraced(request: EmbeddingRequest): EmbeddingResult {
        val m = model(request.model, "embedding") { it.embeddingModel(request.model.modelName) }
        if (request.values.isEmpty()) return EmbeddingResult(emptyList(), AiUsage.ZERO_COMPLETE, emptyList(), request.model)
        val chunks = request.values.chunked(m.maxEmbeddingsPerCall ?: request.values.size)
        val opts = EmbedOptions(request.dimensions, request.headers, request.providerOptions, request.metadata)
        val gate = Semaphore(if (m.supportsParallelCalls) request.maxParallelCalls else 1)
        val results = coroutineScope {
            chunks.map { chunk -> async { gate.withPermit { withRetries(request.maxRetries) { m.embed(chunk, opts) } } } }.awaitAll()
        }
        return EmbeddingResult(
            embeddings = results.flatMap { it.embeddings },
            usage = results.map { it.usage }.reduce { a, b -> a + b },
            warnings = results.flatMap { it.warnings },
            model = request.model,
        )
    }

    override suspend fun generateVideo(request: VideoRequest, pollIntervalMillis: Long, timeoutMillis: Long): VideoJob =
        traced(AiOperation.Video, request.model, emptyMap(), { it.usage.tokens }) {
            super.generateVideo(request, pollIntervalMillis, timeoutMillis)
        }

    override suspend fun compact(request: CompactRequest): CompactResult =
        traced(AiOperation.Compact, request.model, emptyMap(), { it.usage }) {
            model(request.model, "compact") { it.compactionModel(request.model.modelName) }.compact(request)
        }

    override suspend fun moderate(request: ModerationRequest): ModerationResult =
        traced(AiOperation.Moderate, request.model, emptyMap(), { it.usage }) {
            model(request.model, "moderation") { it.moderationModel(request.model.modelName) }.moderate(request)
        }

    override fun imageModel(model: AiModelId): AiImageModel =
        model(model, "image") { it.imageModel(model.modelName) }

    override fun videoModel(model: AiModelId): AiVideoModel =
        model(model, "video") { it.videoModel(model.modelName) }

    override suspend fun generateImage(request: ImageRequest): ImageGenerationResult =
        traced(AiOperation.Image, request.model, emptyMap(), { it.usage }) { generateImageUntraced(request) }

    private suspend fun generateImageUntraced(request: ImageRequest): ImageGenerationResult {
        val m = imageModel(request.model)
        require(request.n > 0 && request.maxRetries >= 0)
        require(request.size == null || request.aspectRatio == null)
        require(request.mask == null || request.images.isNotEmpty())
        require(request.images.isEmpty() || m.supportsEditing) { "model does not support image editing" }
        val perCall = minOf(request.maxImagesPerCall ?: m.maxImagesPerCall, m.maxImagesPerCall)
        require(perCall > 0)
        require(request.maxParallelCalls > 0)
        val batches = 1 + (request.n - 1) / perCall
        val results = mutableListOf<ImageResult>()
        for (start in 0 until batches step request.maxParallelCalls) {
            val count = minOf(request.maxParallelCalls, batches - start)
            results += coroutineScope {
                List(count) { offset ->
                    val n = minOf(perCall, request.n - (start + offset) * perCall)
                    async {
                        withRetries(request.maxRetries) {
                            m.generate(ImageOptions(request.prompt, n, request.size, request.aspectRatio, request.seed,
                                request.providerOptions, request.headers, request.images, request.mask, request.quality, request.outputFormat))
                        }
                    }
                }.awaitAll()
            }
        }
        val images = results.flatMap { it.images }
        val outputs = results.flatMap { it.outputs }
        if (outputs.isEmpty()) throw AiException(AiError.Unknown("no image generated by ${request.model}", null))
        val warnings = results.flatMap { it.warnings }.toMutableList()
        if (outputs.size != request.n) warnings += neton.ai.model.AiWarning(
            neton.ai.model.AiWarning.Type.OTHER, "n", "requested ${request.n} images, received ${outputs.size}"
        )
        return ImageGenerationResult(images, results.map { it.usage }.reduce { a, b -> a + b }, warnings, outputs)
    }

    override suspend fun generateSpeech(model: AiModelId, options: SpeechOptions, maxRetries: Int): SpeechResult {
        val m = model(model, "speech") { it.speechModel(model.modelName) }
        return traced(AiOperation.Speech, model, emptyMap(), { AiUsage.UNKNOWN }) { withRetries(maxRetries) { m.generate(options) } }
    }

    override suspend fun transcribe(model: AiModelId, options: TranscriptionOptions, maxRetries: Int): TranscriptionResult {
        val m = model(model, "transcription") { it.transcriptionModel(model.modelName) }
        return traced(AiOperation.Transcribe, model, emptyMap(), { AiUsage.UNKNOWN }) { withRetries(maxRetries) { m.transcribe(options) } }
    }

    override suspend fun rerank(model: AiModelId, query: String, documents: List<String>, topN: Int?, maxRetries: Int): RerankResult {
        if (documents.isEmpty()) return RerankResult(emptyList())
        val m = model(model, "reranking") { it.rerankingModel(model.modelName) }
        return traced(AiOperation.Rerank, model, emptyMap(), { AiUsage.UNKNOWN }) { withRetries(maxRetries) { m.rerank(query, documents, topN) } }
    }

    override suspend fun close() {
        // 不拥有 HttpClient：创建者负责关闭
    }
}

/** 给 provider 的语言模型套上配置的中间件（[AiConfig.middleware]）。 */
internal class MiddlewareProvider(private val inner: AiProvider, private val middleware: List<AiModelMiddleware>) : AiProvider by inner {
    override fun languageModel(modelId: String): AiLanguageModel? = inner.languageModel(modelId)?.withMiddleware(middleware)
}
