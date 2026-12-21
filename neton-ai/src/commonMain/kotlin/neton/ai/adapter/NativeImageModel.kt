package neton.ai.adapter

import kotlin.io.encoding.Base64
import kotlinx.serialization.json.*
import neton.ai.*
import neton.ai.adapter.openaicompatible.*
import neton.ai.internal.ModelMapping
import neton.ai.protocol.codec.GeminiCodec
import neton.ai.protocol.transport.AzureUpstream
import neton.ai.protocol.usage.UsageCompleteness
import neton.ai.provider.*
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody

@neton.ai.ExperimentalNetonAiApi
enum class ImageProtocol { Google, DashScope, Doubao, MiniMax, SiliconFlow, Glm, Xai, Azure }

/** Synchronous image families only. Do not retry an unacknowledged paid POST. */
@neton.ai.ExperimentalNetonAiApi
class NativeImageModel(
    override val provider: String,
    override val modelId: String,
    private val client: HttpClient,
    private val base: String,
    private val protocol: ImageProtocol,
    private val version: String? = null,
    private val auth: suspend () -> Map<String,String>,
) : AiImageModel {
    private val imagen = protocol == ImageProtocol.Google && modelId.startsWith("imagen-")
    override val supportsEditing = !imagen && protocol in setOf(ImageProtocol.Google, ImageProtocol.DashScope,
        ImageProtocol.Doubao, ImageProtocol.SiliconFlow)
    override val maxImagesPerCall = when {
        imagen || protocol in setOf(ImageProtocol.MiniMax,ImageProtocol.SiliconFlow,ImageProtocol.DashScope) -> 4
        else -> 1
    }

    fun path() = when (protocol) {
        ImageProtocol.Google -> "/models/$modelId:" + if (imagen) "predict" else "generateContent"
        ImageProtocol.DashScope -> "/api/v1/services/aigc/multimodal-generation/generation"
        ImageProtocol.Doubao -> "/api/v3/images/generations"
        ImageProtocol.MiniMax -> "/v1/image_generation"
        ImageProtocol.SiliconFlow, ImageProtocol.Xai -> "/v1/images/generations"
        ImageProtocol.Glm -> "/api/paas/v4/images/generations"
        ImageProtocol.Azure -> AzureUpstream.path("/v1/images/generations",modelId,version)
    }

    fun encode(o: ImageOptions): JsonObject = buildJsonObject {
        require(o.n in 1..maxImagesPerCall && o.mask == null)
        require(o.images.isEmpty() || supportsEditing)
        require(o.size == null || o.aspectRatio == null)
        val google = protocol == ImageProtocol.Google
        if (o.size != null) require(!google && protocol !in setOf(ImageProtocol.MiniMax,ImageProtocol.Xai))
        if (o.aspectRatio != null) require(google || protocol in setOf(ImageProtocol.MiniMax,ImageProtocol.Xai))
        if (o.seed != null) require(imagen || protocol in setOf(ImageProtocol.Doubao, ImageProtocol.SiliconFlow,ImageProtocol.DashScope))
        require(o.quality == null || protocol == ImageProtocol.Azure)
        require(o.outputFormat == null || protocol == ImageProtocol.Azure)
        val extra = o.providerOptions[provider].orEmpty()
        val allowed = when (protocol) {
            ImageProtocol.SiliconFlow -> setOf("negative_prompt","num_inference_steps","guidance_scale","cfg")
            ImageProtocol.Doubao -> setOf("watermark","guidance_scale","response_format")
            ImageProtocol.MiniMax -> setOf("prompt_optimizer","aigc_watermark","response_format")
            ImageProtocol.DashScope -> setOf("watermark","negative_prompt","prompt_extend")
            ImageProtocol.Google -> if (imagen) setOf("personGeneration","safetySetting") else setOf("imageSize")
            ImageProtocol.Xai -> setOf("response_format","resolution")
            else -> emptySet()
        }
        require(extra.keys.all { it in allowed })
        val images = o.images.map { MediaSource.Bytes(it).imageValue() }
        if (!google && protocol != ImageProtocol.Azure) put("model",modelId)
        if (!google && protocol != ImageProtocol.DashScope) {
            put("prompt",o.prompt)
            extra.forEach { (k,v) -> put(k,v) }
        }
        when (protocol) {
            ImageProtocol.Google -> if (imagen) {
                putJsonArray("instances") { addJsonObject { put("prompt",o.prompt) } }
                putJsonObject("parameters") {
                    put("sampleCount",o.n)
                    o.aspectRatio?.let { put("aspectRatio",it) }
                    o.seed?.let { put("seed",it) }
                    extra.forEach { (k,v) -> put(k,v) }
                }
            } else {
                putJsonArray("contents") { addJsonObject {
                    put("role","user")
                    putJsonArray("parts") {
                        addJsonObject { put("text",o.prompt) }
                        images.forEach { uri -> addJsonObject { putJsonObject("inlineData") {
                            put("mimeType",uri.substringAfter("data:").substringBefore(';'))
                            put("data",uri.substringAfter(','))
                        } } }
                    }
                } }
                putJsonObject("generationConfig") {
                    putJsonArray("responseModalities") { add("TEXT"); add("IMAGE") }
                    if (o.aspectRatio != null || extra.isNotEmpty()) putJsonObject("imageConfig") {
                        o.aspectRatio?.let { put("aspectRatio",it) }
                        extra.forEach { (k,v) -> put(k,v) }
                    }
                }
            }
            ImageProtocol.DashScope -> {
                putJsonObject("input") { putJsonArray("messages") { addJsonObject {
                    put("role","user")
                    putJsonArray("content") {
                        images.forEach { uri -> addJsonObject { put("image",uri) } }
                        addJsonObject { put("text",o.prompt) }
                    }
                } } }
                putJsonObject("parameters") {
                    put("n",o.n)
                    o.size?.let { put("size",it.replace('x','*')) }
                    o.seed?.let { put("seed",it) }
                    extra.forEach { (k,v) -> put(k,v) }
                }
            }
            ImageProtocol.SiliconFlow -> {
                require(images.size <= 3)
                put("batch_size",o.n)
                o.size?.let { put("image_size",it) }
                o.seed?.let { put("seed",it) }
                images.forEachIndexed { i,uri -> put(if (i == 0) "image" else "image${i+1}",uri) }
            }
            ImageProtocol.Doubao -> {
                o.size?.let { put("size",it) }
                o.seed?.let { put("seed",it) }
                if (images.size == 1) put("image",images.first())
                else if (images.isNotEmpty()) putJsonArray("image") { images.forEach { add(it) } }
            }
            ImageProtocol.MiniMax, ImageProtocol.Xai -> {
                put("n",o.n)
                o.aspectRatio?.let { put("aspect_ratio",it) }
            }
            ImageProtocol.Azure, ImageProtocol.Glm -> {
                o.size?.let { put("size",it) }
                o.quality?.let { put("quality",it) }
                o.outputFormat?.let { put("output_format",it) }
            }
        }
    }

    override suspend fun generate(options: ImageOptions): ImageResult {
        require(options.headers.keys.none { it.lowercase() in setOf("authorization","api-key","host","x-goog-api-key","content-type") })
        val body = encode(options)
        val headers = auth()
        val api = OpenAiHttp(provider,client,base) { headers }
        val r = api.json(api.post(path(),HttpClientBody.Json(body.toString()),options.headers,modelId).body)
        return try { decode(r) } catch (_: IllegalArgumentException) { invalidMedia() }
    }

    fun decode(r: JsonObject): ImageResult {
        fun JsonObject.array(key: String) = (get(key) as? JsonArray).orEmpty()
        val out = mutableListOf<MediaOutput>()
        fun inline(data: String?, mime: String? = null) {
            val bytes = Base64.decode(requireNotNull(data).substringAfter(";base64,"))
            require(bytes.isNotEmpty())
            val type = mime ?: when {
                data.startsWith("/9j") -> "image/jpeg"
                data.startsWith("UklGR") -> "image/webp"
                data.startsWith("iVBOR") -> "image/png"
                else -> "application/octet-stream"
            }
            out += MediaOutput.File(GeneratedFile(bytes,type))
        }
        fun link(value: String?) {
            val url = requireNotNull(value)
            if (url.startsWith("data:image/")) inline(url,url.substringAfter("data:").substringBefore(';'))
            else out += MediaOutput.Url(url)
        }
        if (r["error"] != null && r["error"] != JsonNull) invalidMedia()
        when (protocol) {
            ImageProtocol.Google -> if (imagen) r.array("predictions").forEach {
                inline(it.jsonObject.string("bytesBase64Encoded"),it.jsonObject.string("mimeType"))
            } else r.array("candidates").forEach { candidate ->
                candidate.jsonObject["content"]?.jsonObject?.array("parts")?.forEach { part ->
                    val file = part.jsonObject["inlineData"] ?: part.jsonObject["inline_data"]
                    if (file != null) inline(file.jsonObject.string("data"),file.jsonObject.string("mimeType") ?: file.jsonObject.string("mime_type"))
                }
            }
            ImageProtocol.MiniMax -> {
                val code = r["base_resp"]?.jsonObject?.get("status_code")?.jsonPrimitive?.intOrNull
                if (code != null && code != 0) invalidMedia()
                val data = r["data"] as? JsonObject ?: invalidMedia()
                data.array("image_urls").forEach { link(it.jsonPrimitive.contentOrNull) }
                data.array("image_base64").forEach { inline(it.jsonPrimitive.contentOrNull) }
            }
            ImageProtocol.DashScope -> {
                val output = r["output"] as? JsonObject ?: invalidMedia()
                output.array("choices").forEach { choice ->
                    choice.jsonObject["message"]?.jsonObject?.array("content")?.forEach {
                        it.jsonObject.string("image")?.let(::link)
                    }
                }
                if (out.isEmpty()) output.array("results").forEach { link(it.jsonObject.string("url")) }
            }
            else -> r.array(if ("images" in r) "images" else "data").forEach {
                val data = it.jsonObject.string("b64_json")
                if (data != null) inline(data) else link(it.jsonObject.string("url"))
            }
        }
        if (out.isEmpty()) invalidMedia()
        val usage = (r["usageMetadata"] as? JsonObject)?.let {
            ModelMapping.toUsage(GeminiCodec.decodeUsage(it, UsageCompleteness.COMPLETE))
        } ?: MediaUsage.reported(r,null,true).tokens
        return ImageResult(out.filterIsInstance<MediaOutput.File>().map { it.file },usage,outputs=out)
    }
}
