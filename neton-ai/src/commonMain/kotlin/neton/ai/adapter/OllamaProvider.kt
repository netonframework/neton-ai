package neton.ai.adapter

import kotlinx.serialization.json.*
import neton.ai.AiError
import neton.ai.AiException
import neton.ai.model.AiLanguageModel
import neton.ai.protocol.ir.WireFormat
import neton.ai.protocol.profile.ProviderProfiles
import neton.ai.protocol.transport.ByteStreamDecoder
import neton.ai.protocol.transport.Utf8StreamDecoder
import neton.ai.provider.AiProvider
import neton.http.client.HttpClient

/** Native /api/chat. Each collector owns its UTF-8 decoder, NDJSON buffer and call indices. */
@neton.ai.ExperimentalNetonAiApi
class OllamaProvider(
    override val id: String, private val http: HttpClient,
    baseUrl: String = "http://localhost:11434", private val apiKey: String? = null,
) : AiProvider {
    private val base = baseUrl.trimEnd('/')
    init { require(base.startsWith("https://") || base.matches(Regex("http://(localhost|127[.]0[.]0[.]1)(:[0-9]+)?"))) }
    private val endpoint = object : ProtocolEndpoint {
        override fun url(modelName: String, stream: Boolean) = "$base/api/chat"
        override fun headers(stream: Boolean) = apiKey?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
        override fun prepare(body: JsonObject) = ollamaRequest(body)
        override fun response(body: JsonObject) = OllamaFrames().response(body,false)
        override fun streamDecoder() = OllamaFrames()
    }
    override fun languageModel(modelId: String): AiLanguageModel =
        ProtocolTextModel(id,modelId,WireFormat.OPENAI_CHAT,http,endpoint,ProviderProfiles.OLLAMA)
}

@neton.ai.ExperimentalNetonAiApi
fun ollamaRequest(body: JsonObject) = buildJsonObject {
    put("model",body.getValue("model"))
    put("stream",body["stream"] ?: JsonPrimitive(false))
    for (k in listOf("tools","keep_alive","format","think")) body[k]?.let { put(k,it) }
    body["reasoning_effort"]?.let { if ("think" !in body) put("think",it.jsonPrimitive.content != "none") }
    body["response_format"]?.jsonObject?.let { format ->
        put("format",format["json_schema"]?.jsonObject?.get("schema") ?: JsonPrimitive("json"))
    }
    putJsonObject("options") {
        for (k in listOf("temperature","top_p","stop","seed","frequency_penalty","presence_penalty"))
            body[k]?.let { put(k,it) }
        body["max_tokens"]?.let { put("num_predict",it) }
        body["options"]?.jsonObject?.forEach { (k,v) -> put(k,v) }
    }
    putJsonArray("messages") {
        val toolNames = mutableMapOf<String,String>()
        for (value in body.getValue("messages").jsonArray) {
            val message = value.jsonObject
            addJsonObject {
                put("role",message.getValue("role"))
                val content = message["content"]
                if (content is JsonArray) {
                    val text = mutableListOf<String>()
                    val images = mutableListOf<String>()
                    content.forEach { part ->
                        val obj = part.jsonObject
                        when (obj["type"]?.jsonPrimitive?.content) {
                            "text" -> text += obj.getValue("text").jsonPrimitive.content
                            "image_url" -> {
                                val uri = obj.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content
                                require(uri.startsWith("data:image/") && ";base64," in uri)
                                images += uri.substringAfter(";base64,")
                            }
                            else -> throw IllegalArgumentException("unsupported Ollama message part")
                        }
                    }
                    put("content",text.joinToString(""))
                    if (images.isNotEmpty()) putJsonArray("images") { images.forEach { add(it) } }
                } else put("content",(content as? JsonPrimitive)?.contentOrNull.orEmpty())
                message["reasoning_content"]?.let { put("thinking",it) }
                message["tool_call_id"]?.let { put("tool_name",requireNotNull(toolNames[it.jsonPrimitive.content])) }
                message["tool_calls"]?.let { calls -> putJsonArray("tool_calls") {
                    calls.jsonArray.forEach {
                        val f = it.jsonObject.getValue("function").jsonObject
                        toolNames[it.jsonObject.getValue("id").jsonPrimitive.content] = f.getValue("name").jsonPrimitive.content
                        addJsonObject { putJsonObject("function") {
                            put("name",f.getValue("name"))
                            put("arguments",Json.parseToJsonElement(f.getValue("arguments").jsonPrimitive.content).jsonObject)
                        } }
                    }
                } }
            }
        }
    }
}

@neton.ai.ExperimentalNetonAiApi
class OllamaFrames : ByteStreamDecoder {
    private val utf8 = Utf8StreamDecoder()
    private val pending = StringBuilder()
    private var index = 0
    private val prefix = kotlin.random.Random.nextLong().toULong().toString(16)
    private var done = false
    fun response(value: JsonObject, stream: Boolean): JsonObject {
        if (done || "error" in value) throw AiException(AiError.Unknown("invalid Ollama response",null))
        done = value["done"]?.jsonPrimitive?.booleanOrNull == true
        if (!stream && !done) throw AiException(AiError.Unknown("incomplete Ollama response",null))
        val msg = value["message"]?.jsonObject ?: JsonObject(emptyMap())
        return buildJsonObject {
            value["model"]?.let { put("model",it) }
            putJsonArray("choices") { addJsonObject {
                put("index",0)
                putJsonObject(if (stream) "delta" else "message") {
                    put("role","assistant")
                    msg["content"]?.let { put("content",it) }
                    msg["thinking"]?.let { put("reasoning_content",it) }
                    msg["tool_calls"]?.let { calls -> putJsonArray("tool_calls") {
                        calls.jsonArray.forEach { call ->
                            val f = call.jsonObject.getValue("function").jsonObject
                            addJsonObject {
                                put("index",index)
                                put("id","call_${prefix}_${index++}")
                                put("type","function")
                                putJsonObject("function") {
                                    put("name",f.getValue("name"))
                                    put("arguments",f.getValue("arguments").toString())
                                }
                            }
                        }
                    } }
                }
                if (done) put("finish_reason",if (index > 0) "tool_calls" else value["done_reason"]?.jsonPrimitive?.content ?: "stop")
            } }
            if ("prompt_eval_count" in value || "eval_count" in value) putJsonObject("usage") {
                value["prompt_eval_count"]?.let { put("prompt_tokens",it) }
                value["eval_count"]?.let { put("completion_tokens",it) }
            }
        }
    }
    override fun feed(bytes: ByteArray) = parse(utf8.decode(bytes))
    override fun finish() = parse(utf8.flush() + "\n")
    private fun parse(text: String): String = buildString {
        pending.append(text)
        while (true) {
            val end = pending.indexOf("\n")
            if (end < 0) break
            val line = pending.substring(0,end).trim()
            pending.deleteRange(0,end+1)
            if (line.isEmpty()) continue
            val item = Json.parseToJsonElement(line).jsonObject
            append("data: ").append(response(item,true)).append("\n\n")
            if (done) append("data: [DONE]\n\n")
        }
    }
}
