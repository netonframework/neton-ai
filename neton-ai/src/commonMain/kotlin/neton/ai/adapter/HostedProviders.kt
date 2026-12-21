package neton.ai.adapter

import kotlinx.serialization.json.*
import neton.ai.model.AiLanguageModel
import neton.ai.protocol.ir.WireFormat
import neton.ai.protocol.profile.ProviderProfiles
import neton.ai.protocol.transport.*
import neton.ai.protocol.transport.aws.SigV4
import neton.ai.protocol.transport.google.GoogleAccessTokens
import neton.ai.provider.*
import neton.http.client.HttpClient

internal fun checkedModel(id: String): String = id.also {
    require(it.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.@:-]*")))
}

@neton.ai.ExperimentalNetonAiApi
class BedrockProvider(
    override val id: String, private val http: HttpClient, private val region: String,
    private val credentials: SigV4.Credentials, private val converse: Boolean = true,
) : AiProvider {
    init { require(region.matches(Regex("[a-z0-9-]+"))) }
    private val endpoint = object : ProtocolEndpoint {
        override fun url(modelName: String, stream: Boolean): String {
            val path = if (converse) BedrockUpstream.conversePath(modelName,stream)
                       else BedrockUpstream.anthropicPath(modelName,stream)
            return "https://bedrock-runtime.$region.amazonaws.com$path"
        }
        override fun prepare(body: JsonObject) =
            if (converse) BedrockUpstream.converseBody(body) else BedrockUpstream.anthropicBody(body)
        override fun headers(stream: Boolean) = emptyMap<String,String>()
        override suspend fun signedHeaders(url: String, body: String, stream: Boolean) =
            BedrockUpstream.signedHeaders(credentials,region,"POST",url,body,kotlin.time.Clock.System.now().toEpochMilliseconds())
        override fun streamDecoder() = BedrockUpstream.streamDecoder()
    }
    override fun languageModel(modelId: String): AiLanguageModel = ProtocolTextModel(id,modelId,
        if (converse) WireFormat.BEDROCK_CONVERSE else WireFormat.ANTHROPIC, http,endpoint,ProviderProfiles.CONSERVATIVE)
}

@neton.ai.ExperimentalNetonAiApi
class VertexProvider(
    override val id: String, private val http: HttpClient, private val project: String,
    private val location: String, private val credential: String, private val anthropic: Boolean = false,
) : AiProvider {
    init {
        require(project.matches(Regex("[a-zA-Z0-9_-]+")) && location.matches(Regex("[a-z0-9-]+")))
        require(credential.isNotBlank())
        if (credential.trimStart().startsWith("{")) {
            val uri = Json.parseToJsonElement(credential).jsonObject["token_uri"]?.jsonPrimitive?.content
            require(uri == null || uri == GoogleAccessTokens.DEFAULT_TOKEN_URI)
        }
    }
    private val tokens = GoogleAccessTokens(http)
    private val origin = if (location == "global") "https://aiplatform.googleapis.com" else "https://$location-aiplatform.googleapis.com"
    private val endpoint = object : ProtocolEndpoint {
        override fun url(modelName: String, stream: Boolean) = origin + if (anthropic)
            VertexUpstream.anthropicPath(project,location,modelName,stream)
            else VertexUpstream.geminiPath(project,location,modelName,stream)
        override fun prepare(body: JsonObject) = if (anthropic) VertexUpstream.anthropicBody(body) else body
        override fun headers(stream: Boolean) = if (stream) mapOf("Accept" to "text/event-stream") else emptyMap()
        override suspend fun signedHeaders(url: String, body: String, stream: Boolean) =
            headers(stream) + ("Authorization" to "Bearer " + tokens.bearer(credential))
    }
    override fun languageModel(modelId: String): AiLanguageModel = ProtocolTextModel(id,checkedModel(modelId),
        if (anthropic) WireFormat.ANTHROPIC else WireFormat.GEMINI,http,endpoint,ProviderProfiles.CONSERVATIVE)

    override fun imageModel(modelId: String): AiImageModel? = if (anthropic) null else
        NativeImageModel(id,checkedModel(modelId),http,"$origin/v1/projects/$project/locations/$location/publishers/google",
            ImageProtocol.Google) { mapOf("Authorization" to "Bearer " + tokens.bearer(credential)) }
}

@neton.ai.ExperimentalNetonAiApi
class AzureProvider(
    override val id: String, private val http: HttpClient, baseUrl: String, private val apiKey: String,
    private val apiVersion: String = AzureUpstream.DEFAULT_API_VERSION,
) : AiProvider {
    private val base = baseUrl.trimEnd('/')
    init { require(base.startsWith("https://") && apiVersion.matches(Regex("[0-9A-Za-z-]+"))) }
    private val endpoint = object : ProtocolEndpoint {
        override fun url(modelName: String, stream: Boolean) = base + AzureUpstream.path("/v1/chat/completions",modelName,apiVersion)
        override fun headers(stream: Boolean) = AzureUpstream.headers(apiKey)
    }
    override fun languageModel(modelId: String): AiLanguageModel = ProtocolTextModel(id,checkedModel(modelId),
        WireFormat.OPENAI_CHAT,http,endpoint,ProviderProfiles.AZURE)
    override fun imageModel(modelId: String): AiImageModel =
        NativeImageModel(id,checkedModel(modelId),http,base, ImageProtocol.Azure,apiVersion) { AzureUpstream.headers(apiKey) }
}
