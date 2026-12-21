package neton.ai.adapter.openaicompatible

import kotlinx.serialization.json.*
import neton.ai.*
import neton.ai.internal.ModelMapping
import neton.ai.protocol.codec.OpenAiResponsesCodec
import neton.ai.protocol.endpoint.Endpoint
import neton.ai.protocol.endpoint.EndpointUsageExtractor
import neton.http.client.HttpClientBody

internal class OpenAiOperations(private val api: OpenAiHttp, private val name: String) : AiCompactionModel, AiModerationModel {
    private suspend fun send(path: String, headers: Map<String,String>, body: JsonObject): JsonObject {
        require(headers.keys.none { it.lowercase() in setOf("authorization","api-key","host","content-type") })
        val result = api.json(api.post(path,HttpClientBody.Json(body.toString()),headers,name).body)
        return result
    }

    override suspend fun compact(request: CompactRequest): CompactResult {
        require(request.model == AiModelId(api.provider,name))
        val result = send("/responses/compact", request.headers, buildJsonObject {
            request.options.forEach { (k,v) -> put(k,v) }
            put("model", name)
            request.input?.let { put("input",it) }
            request.previousResponseId?.let { put("previous_response_id",it) }
            request.instructions?.let { put("instructions",it) }
        })
        return OperationWire.compact(result)
    }

    override suspend fun moderate(request: ModerationRequest): ModerationResult {
        require(request.model == AiModelId(api.provider,name))
        val textOnly = request.input.all { it is ModerationInput.Text }
        val body = buildJsonObject {
            put("model",name)
            putJsonArray("input") {
                request.input.forEach { part ->
                    when (part) {
                        is ModerationInput.Text -> if (textOnly) add(part.text) else addJsonObject {
                            put("type","text"); put("text",part.text)
                        }
                        is ModerationInput.Image -> addJsonObject {
                            put("type","image_url"); putJsonObject("image_url") { put("url",part.source.imageValue()) }
                        }
                    }
                }
            }
        }
        val result = send("/moderations",request.headers,body)
        return OperationWire.moderation(result, if (textOnly) request.input.size else null)
    }
}

@neton.ai.ExperimentalNetonAiApi
object OperationWire {
    private fun invalid(): Nothing = throw AiException(AiError.Unknown("invalid upstream operation response",null))
    private fun JsonObject.required(key: String) = string(key)?.takeIf { it.isNotBlank() } ?: invalid()

    fun compact(result: JsonObject): CompactResult {
        if (result["error"] != null && result["error"] != JsonNull) invalid()
        val output = result["output"] as? JsonArray ?: invalid()
        if (output.isEmpty() || output.any { it !is JsonObject }) invalid()
        val usage = (result["usage"] as? JsonObject)?.let(OpenAiResponsesCodec::decodeUsage)
        return CompactResult(result.required("id"),output,ModelMapping.toUsage(usage),result)
    }

    fun moderation(result: JsonObject, textCount: Int?): ModerationResult {
        if (result["error"] != null && result["error"] != JsonNull) invalid()
        val items = result["results"] as? JsonArray ?: invalid()
        if (items.isEmpty() || (textCount != null && items.size != textCount)) invalid()
        fun bool(v: JsonElement?) = (v as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid()
        val decisions = items.map { item ->
            val o = item as? JsonObject ?: invalid()
            val categories = (o["categories"] as? JsonObject ?: invalid()).mapValues { bool(it.value) }
            val scores = (o["category_scores"] as? JsonObject ?: invalid()).mapValues {
                (it.value as? JsonPrimitive)?.takeUnless { n -> n.isString }?.doubleOrNull?.takeIf { n -> n in 0.0..1.0 } ?: invalid()
            }
            if (categories.isEmpty() || categories.keys != scores.keys) invalid()
            val applied = (o["category_applied_input_types"] as? JsonObject)?.mapValues {
                (it.value as? JsonArray ?: invalid()).map { v -> (v as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: invalid() }
            }.orEmpty()
            ModerationDecision(bool(o["flagged"]),categories,scores,applied)
        }
        val usage = EndpointUsageExtractor.extract(Endpoint.MODERATIONS,null,result.toString()).tokens
        return ModerationResult(result.required("id"),result.required("model"),decisions,ModelMapping.toUsage(usage))
    }
}
