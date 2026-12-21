package neton.ai

import kotlinx.serialization.json.*

/** Scoped to one provider ID. An absent policy never opts the caller into cache retention. */
@neton.ai.ExperimentalNetonAiApi
sealed interface PromptCache {
    class OpenAI(val key: String, val retention: String? = null) : PromptCache {
        init { require(key.isNotBlank() && (retention == null || retention in setOf("in_memory","24h"))) }
    }
    class Anthropic(val ttl: String = "5m", val systemOnly: Boolean = false) : PromptCache {
        init { require(ttl == "5m" || ttl == "1h") }
    }
    class Gemini(val cachedContent: String) : PromptCache {
        init { require(cachedContent.matches(Regex("(projects/[A-Za-z0-9_-]+/locations/[A-Za-z0-9_-]+/)?cachedContents/[A-Za-z0-9_-]+"))) }
    }
}

internal const val SYSTEM_CACHE = "__neton_system_cache"
internal fun PromptCache.fields() = buildJsonObject {
    when (this@fields) {
        is PromptCache.OpenAI -> {
            put("prompt_cache_key",key)
            retention?.let { put("prompt_cache_retention",it) }
        }
        is PromptCache.Gemini -> put("cachedContent",cachedContent)
        is PromptCache.Anthropic -> putJsonObject(if (systemOnly) SYSTEM_CACHE else "cache_control") {
            put("type","ephemeral")
            put("ttl",this@fields.ttl)
        }
    }
}
