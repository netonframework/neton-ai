// neton-ai/src/commonMain/kotlin/neton/ai/config/ProvidersBuilder.kt
package neton.ai.config

@neton.ai.ExperimentalNetonAiApi
class ProvidersBuilder internal constructor(internal val target: MutableMap<String, ProviderSpec>) {
    private val idPattern = Regex("[a-zA-Z0-9._-]+")

    fun openAiCompatible(id: String, block: OpenAiCompatibleSpec.() -> Unit) {
        require(idPattern.matches(id)) { "Invalid provider id '$id' (allowed: [a-zA-Z0-9._-]+)" }
        require(id !in target) { "Duplicate provider id '$id'" }
        target[id] = OpenAiCompatibleSpec(id).apply(block)
    }

    /** NetonAPI uses the OpenAI-compatible wire protocol. Select a gateway model via routing. */
    fun netonApi(apiKey: String, baseUrl: String = "https://api.neton.cloud/v1", id: String = "netonapi",
                 api: String = "chat") {
        require(apiKey.isNotBlank()) { "NetonAPI key required" }
        require(api == "chat" || api == "responses") { "Expected chat or responses" }
        require(baseUrl.startsWith("https://") && baseUrl.trimEnd('/').endsWith("/v1")) {
            "NetonAPI requires an HTTPS base URL ending in /v1"
        }
        openAiCompatible(id) {
            this.apiKey = apiKey
            this.baseUrl = baseUrl.trimEnd('/')
            this.api = api
        }
    }

    fun gemini(id: String, block: GeminiSpec.() -> Unit) {
        require(idPattern.matches(id)) { "Invalid provider id '$id'" }
        require(id !in target) { "Duplicate provider id '$id'" }
        target[id] = GeminiSpec(id).apply(block)
    }

    fun anthropic(id: String, block: AnthropicSpec.() -> Unit) {
        require(idPattern.matches(id)) { "Invalid provider id '$id'" }
        require(id !in target) { "Duplicate provider id '$id'" }
        target[id] = AnthropicSpec(id).apply(block)
    }
}
