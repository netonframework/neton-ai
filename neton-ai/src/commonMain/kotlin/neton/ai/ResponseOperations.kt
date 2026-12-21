package neton.ai

import kotlinx.serialization.json.*

/** Preserve opaque compaction items for subsequent Responses calls. */
@neton.ai.ExperimentalNetonAiApi
class CompactRequest(
    val model: AiModelId,
    val input: JsonElement? = null,
    val previousResponseId: String? = null,
    val instructions: String? = null,
    val options: JsonObject = JsonObject(emptyMap()),
    val headers: Map<String,String> = emptyMap(),
) {
    init {
        require(input != null || !previousResponseId.isNullOrBlank())
        require(previousResponseId == null || previousResponseId.isNotBlank())
        require(input == null || (input is JsonArray && input.isNotEmpty()) ||
            (input is JsonPrimitive && input.isString && input.content.isNotBlank()))
        require(options.keys.all { it in setOf("tools","parallel_tool_calls","reasoning","service_tier",
            "prompt_cache_key","prompt_cache_options","prompt_cache_retention","text") })
    }
}

@neton.ai.ExperimentalNetonAiApi
class CompactResult(val id: String, val output: JsonArray, val usage: AiUsage, val raw: JsonObject)

@neton.ai.ExperimentalNetonAiApi
fun interface AiCompactionModel {
    suspend fun compact(request: CompactRequest): CompactResult
}

@neton.ai.ExperimentalNetonAiApi
sealed interface ModerationInput {
    class Text(val text: String) : ModerationInput { init { require(text.isNotBlank()) } }
    class Image(val source: MediaSource) : ModerationInput
}

@neton.ai.ExperimentalNetonAiApi
class ModerationRequest(
    val model: AiModelId,
    val input: List<ModerationInput>,
    val headers: Map<String,String> = emptyMap(),
) {
    constructor(model: AiModelId, text: String) : this(model, listOf(ModerationInput.Text(text)))
    init { require(input.isNotEmpty()) }
}

@neton.ai.ExperimentalNetonAiApi
class ModerationDecision(
    val flagged: Boolean,
    val categories: Map<String,Boolean>,
    val scores: Map<String,Double>,
    val appliedInputTypes: Map<String,List<String>>,
)

@neton.ai.ExperimentalNetonAiApi
class ModerationResult(val id: String, val model: String, val results: List<ModerationDecision>, val usage: AiUsage) {
    val flagged: Boolean get() = results.any { it.flagged }
}

@neton.ai.ExperimentalNetonAiApi
fun interface AiModerationModel {
    suspend fun moderate(request: ModerationRequest): ModerationResult
}
