package neton.ai.sample

import neton.ai.*
import neton.ai.adapter.Vendor
import neton.ai.adapter.VendorProvider
import neton.http.client.HttpClient

internal fun dashScope(http: HttpClient, key: String) = AiClient.create {
    provider(VendorProvider("cn", Vendor.Qwen, http, key))
    routing { defaultModel = "cn:qwen-plus" }
}

internal suspend fun checkAndCompact(ai: AiClient, text: String, chat: AiModelId, moderation: AiModelId): CompactResult? {
    val decision = ai.moderate(ModerationRequest(moderation, text))
    if (decision.flagged) return null
    return ai.compact(CompactRequest(chat, kotlinx.serialization.json.JsonPrimitive(text)))
}

internal suspend fun cachedReply(ai: AiClient, rules: String) = ai.generate {
    instructions = rules
    user("请概括规则")
    promptCache("claude", PromptCache.Anthropic("5m", systemOnly = true))
    reasoning = AiReasoning.High
}
