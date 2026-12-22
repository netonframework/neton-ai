package neton.ai.adapter

import neton.ai.adapter.openaicompatible.OpenAiCompatibleProvider
import neton.ai.model.AiLanguageModel
import neton.ai.protocol.profile.ProviderProfiles
import neton.ai.provider.*
import neton.http.client.HttpClient

/** Each base is the vendor origin, before the API version or compatible-mode path. */
@neton.ai.ExperimentalNetonAiApi
enum class Vendor(val profile: String, val origin: String, val chatBase: String = "/v1") {
    DeepSeek("deepseek","https://api.deepseek.com"),
    Qwen("qwen","https://dashscope.aliyuncs.com","/compatible-mode/v1"),
    Kimi("kimi","https://api.moonshot.cn"),
    GLM("glm","https://open.bigmodel.cn","/api/paas/v4"),
    Doubao("doubao","https://ark.cn-beijing.volces.com","/api/v3"),
    MiniMax("minimax","https://api.minimax.io"),
    SiliconFlow("siliconflow","https://api.siliconflow.cn"),
    OpenRouter("openrouter","https://openrouter.ai","/api/v1"),
    Groq("groq","https://api.groq.com","/openai/v1"),
    Together("together","https://api.together.xyz"),
    Fireworks("fireworks","https://api.fireworks.ai","/inference/v1"),
    XAI("xai","https://api.x.ai"),
    Mistral("mistral","https://api.mistral.ai"),
    Ollama("ollama","http://localhost:11434"),
    Vllm("vllm","http://localhost:8000"),
}

@neton.ai.ExperimentalNetonAiApi
class VendorProvider(
    override val id: String, private val vendor: Vendor, private val http: HttpClient,
    private val key: String, baseUrl: String = vendor.origin,
) : AiProvider {
    private val base = baseUrl.trimEnd('/')
    init {
        require(base.startsWith("https://") || base.matches(Regex("http://(localhost|127[.]0[.]0[.]1)(:[0-9]+)?")))
        require(key.isNotBlank() && id.isNotBlank())
    }
    private val chat = OpenAiCompatibleProvider(id,http,base + vendor.chatBase,key,
        profile = requireNotNull(ProviderProfiles.byName(vendor.profile)))
    override fun languageModel(modelId: String): AiLanguageModel = chat.languageModel(modelId)
    override fun embeddingModel(modelId: String): AiEmbeddingModel? = when (vendor) {
        Vendor.Qwen, Vendor.GLM, Vendor.SiliconFlow, Vendor.Mistral, Vendor.Ollama, Vendor.Vllm -> chat.embeddingModel(modelId)
        else -> null
    }
    override fun imageModel(modelId: String): NativeImageModel? {
        val protocol = when (vendor) {
            Vendor.Qwen -> ImageProtocol.DashScope
            Vendor.GLM -> ImageProtocol.Glm
            Vendor.Doubao -> ImageProtocol.Doubao
            Vendor.MiniMax -> ImageProtocol.MiniMax
            Vendor.SiliconFlow -> ImageProtocol.SiliconFlow
            Vendor.XAI -> ImageProtocol.Xai
            else -> return null
        }
        return NativeImageModel(id,modelId,http,base,protocol) { mapOf("Authorization" to "Bearer $key") }
    }
}
