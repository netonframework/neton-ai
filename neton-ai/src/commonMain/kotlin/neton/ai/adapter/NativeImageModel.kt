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

/** Image generation and durable Wan task operations. Do not retry an unacknowledged paid POST. */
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
    private val capability = imagen && "-capability-" in modelId
    override val supportsEditing = capability || !imagen && protocol in setOf(ImageProtocol.Google, ImageProtocol.DashScope,
        ImageProtocol.Doubao, ImageProtocol.SiliconFlow)
    override val maxImagesPerCall = when {
        protocol == ImageProtocol.Doubao -> 15
        imagen || protocol in setOf(ImageProtocol.MiniMax,ImageProtocol.SiliconFlow,ImageProtocol.DashScope) -> 4
        else -> 1
    }

    fun asynchronous(edit: Boolean) = protocol == ImageProtocol.DashScope && WanImages.asynchronous(modelId,edit)
    fun path() = path(false)
    fun path(edit: Boolean) = when (protocol) {
        ImageProtocol.Google -> "/models/$modelId:" + if (imagen) "predict" else "generateContent"
        ImageProtocol.DashScope -> WanImages.path(modelId,edit)
        ImageProtocol.Doubao -> "/api/v3/images/generations"
        ImageProtocol.MiniMax -> "/v1/image_generation"
        ImageProtocol.SiliconFlow, ImageProtocol.Xai -> "/v1/images/generations"
        ImageProtocol.Glm -> "/api/paas/v4/images/generations"
        ImageProtocol.Azure -> AzureUpstream.path("/v1/images/generations",modelId,version)
    }

    fun encode(o: ImageOptions): JsonObject = buildJsonObject {
        require(o.n in 1..maxImagesPerCall)
        require(o.mask == null || (o.images.isNotEmpty() && (protocol == ImageProtocol.DashScope || capability)))
        if (capability) require(o.images.size == 1 && o.mask?.mediaType == "image/png")
        require(o.images.isEmpty() || supportsEditing)
        require(o.size == null || o.aspectRatio == null)
        val google = protocol == ImageProtocol.Google
        if (o.size != null) require(!google && protocol != ImageProtocol.Xai)
        if (o.aspectRatio != null) require(google || protocol in setOf(ImageProtocol.MiniMax,ImageProtocol.Xai))
        if (o.seed != null) require(imagen || protocol in setOf(ImageProtocol.Doubao, ImageProtocol.SiliconFlow,ImageProtocol.DashScope))
        require(o.quality == null || protocol in setOf(ImageProtocol.Azure,ImageProtocol.Glm))
        require(o.outputFormat == null || protocol in setOf(ImageProtocol.Azure,ImageProtocol.Doubao))
        val extra = o.providerOptions[provider].orEmpty().toMutableMap()
        if (protocol == ImageProtocol.MiniMax) {
            extra.remove("watermark")?.let { require("aigc_watermark" !in extra); extra["aigc_watermark"] = it }
            if (extra["response_format"] == JsonPrimitive("b64_json")) extra["response_format"] = JsonPrimitive("base64")
        }
        if (protocol == ImageProtocol.Doubao) o.outputFormat?.let {
            require("output_format" !in extra)
            extra["output_format"] = JsonPrimitive(it)
        }
        val allowed = when (protocol) {
            ImageProtocol.SiliconFlow -> setOf("negative_prompt","num_inference_steps","guidance_scale","cfg","image_strength","controlnet_conditioning_scale")
            ImageProtocol.Doubao -> setOf("watermark","guidance_scale","response_format","optimize_prompt_options","tools","sequential_image_generation","sequential_image_generation_options","output_format")
            ImageProtocol.MiniMax -> setOf("prompt_optimizer","aigc_watermark","response_format","subject_reference","style","negative_prompt")
            ImageProtocol.DashScope -> setOf("watermark","negative_prompt","prompt_extend","steps","scale","thinking_mode",
                "enable_sequential","bbox_list","color_palette","strength","function","x_scale","y_scale",
                "top_scale","bottom_scale","left_scale","right_scale","is_sketch","angle","style","best_quality","add_watermark")
            ImageProtocol.Google -> if (imagen) setOf("personGeneration","safetySetting","addWatermark","enhancePrompt","negativePrompt",
                "outputOptions","language","includeRaiReason","includeSafetyAttributes","editMode","editConfig","guidanceScale","sampleImageSize")
                else setOf("imageSize","personGeneration","imageOutputOptions")
            ImageProtocol.Glm -> setOf("watermark_enabled","user_id","sensitive_word_check","request_id")
            ImageProtocol.Azure -> setOf("background","style","moderation","output_compression","response_format","user")
            ImageProtocol.Xai -> setOf("response_format","resolution")
            else -> emptySet()
        }
        require(extra.keys.all { it in allowed })
        if (protocol == ImageProtocol.DashScope) {
            WanImages.encode(modelId,o,extra).forEach { (k,v) -> put(k,v) }
            return@buildJsonObject
        }
        if (protocol == ImageProtocol.Doubao) {
            val sequential = extra["sequential_image_generation"]?.jsonPrimitive?.content
            require(sequential == null || sequential in setOf("auto","disabled"))
            val config = extra["sequential_image_generation_options"]?.jsonObject
            require(config == null || (config.keys == setOf("max_images") && config["max_images"] == JsonPrimitive(o.n)))
            require(sequential != "disabled" || (o.n == 1 && config == null))
            require(o.n + o.images.size <= 15)
        }
        require(capability || ("editMode" !in extra && "editConfig" !in extra))
        val images = o.images.map { MediaSource.Bytes(it).imageValue() }
        if (!google && protocol != ImageProtocol.Azure) put("model",modelId)
        if (!google && protocol != ImageProtocol.DashScope) {
            put("prompt",o.prompt)
            extra.forEach { (k,v) -> put(k,v) }
        }
        when (protocol) {
            ImageProtocol.Google -> if (imagen) {
                putJsonArray("instances") { addJsonObject {
                    put("prompt",o.prompt)
                    if (capability) putJsonArray("referenceImages") {
                        listOf(o.images.single(),requireNotNull(o.mask)).forEachIndexed { i,file ->
                            require(file.bytes.isNotEmpty())
                            addJsonObject {
                                put("referenceId",i+1)
                                put("referenceType",if (i==0) "REFERENCE_TYPE_RAW" else "REFERENCE_TYPE_MASK")
                                putJsonObject("referenceImage") { put("bytesBase64Encoded",Base64.encode(file.bytes)) }
                                if (i==1) putJsonObject("maskImageConfig") { put("maskMode","MASK_MODE_USER_PROVIDED") }
                            }
                        }
                    }
                } }
                putJsonObject("parameters") {
                    put("sampleCount",o.n)
                    if (capability && "editMode" !in extra) put("editMode","EDIT_MODE_INPAINT_INSERT")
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
            ImageProtocol.DashScope -> error("handled above")
            ImageProtocol.SiliconFlow -> {
                require(images.size <= 3)
                put("batch_size",o.n)
                o.size?.let { put("image_size",it) }
                o.seed?.let { put("seed",it) }
                images.forEachIndexed { i,uri -> put(if (i == 0) "image" else "image${i+1}",uri) }
            }
            ImageProtocol.Doubao -> {
                if (o.n > 1 || "sequential_image_generation_options" in extra || extra["sequential_image_generation"] == JsonPrimitive("auto")) {
                    put("sequential_image_generation","auto")
                    putJsonObject("sequential_image_generation_options") { put("max_images",o.n) }
                }
                o.size?.let { put("size",it) }
                o.seed?.let { put("seed",it) }
                if (images.size == 1) put("image",images.first())
                else if (images.isNotEmpty()) putJsonArray("image") { images.forEach { add(it) } }
            }
            ImageProtocol.MiniMax, ImageProtocol.Xai -> {
                put("n",o.n)
                o.size?.let { size ->
                    val w = size.substringBefore('x').toInt()
                    val h = size.substringAfter('x').toInt()
                    require(w > 0 && h > 0)
                    var a = w
                    var b = h
                    while (b != 0) { val t = a % b; a = b; b = t }
                    val ratio = when (size) {
                        "1792x1024" -> "16:9"
                        "1024x1792" -> "9:16"
                        else -> "${w/a}:${h/a}"
                    }
                    require(ratio in setOf("1:1","16:9","4:3","3:2","2:3","3:4","9:16","21:9"))
                    put("aspect_ratio",ratio)
                }
                o.aspectRatio?.let { put("aspect_ratio",it) }
            }
            ImageProtocol.Azure, ImageProtocol.Glm -> {
                o.size?.let { put("size",it) }
                o.quality?.let { put("quality",it) }
                o.outputFormat?.let { put("output_format",it) }
            }
        }
    }

    suspend fun submit(options: ImageOptions): String {
        require(asynchronous(options.images.isNotEmpty()))
        val result = post(options,true)
        return WanImages.taskId(result)
    }

    suspend fun poll(id: String): WanImageTask {
        require(protocol == ImageProtocol.DashScope)
        val path = WanImages.pollPath(id)
        val headers = auth()
        val api = OpenAiHttp(provider,client,base) { headers }
        val r = api.json(api.get(path,emptyMap(),modelId).body)
        val state = WanImages.state(r,id)
        return WanImageTask(id,state,if (state == "completed") decode(r) else null)
    }

    override suspend fun generate(options: ImageOptions): ImageResult {
        if (asynchronous(options.images.isNotEmpty())) {
            val id = submit(options)
            repeat(120) {
                kotlinx.coroutines.delay(2000)
                val task = poll(id)
                task.result?.let { return it }
                if (task.state in setOf("failed","cancelled")) invalidMedia()
            }
            throw AiException(AiError.Unknown("image task timed out",null))
        }
        val raw = post(options,false)
        return try { decode(raw) } catch (_: IllegalArgumentException) { invalidMedia() }
    }

    private suspend fun post(options: ImageOptions, async: Boolean): JsonObject {
        require(options.headers.keys.none { it.lowercase() in setOf("authorization","api-key","host","x-goog-api-key","content-type","x-dashscope-async") })
        val body = encode(options)
        val headers = auth() + if (async) mapOf("X-DashScope-Async" to "enable") else emptyMap()
        val api = OpenAiHttp(provider,client,base) { headers }
        return api.json(api.post(path(options.images.isNotEmpty()),HttpClientBody.Json(body.toString()),options.headers,modelId).body)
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
                if (out.isEmpty()) output.array("results").forEach {
                    val item = it.jsonObject
                    if ("url" in item) link(item.string("url")) else if ("code" !in item) invalidMedia()
                }
            }
            else -> r.array(if ("images" in r) "images" else "data").forEach {
                val data = it.jsonObject.string("b64_json") ?: it.jsonObject.string("b64_image")
                if (data != null) inline(data) else link(it.jsonObject.string("url") ?: it.jsonObject.string("image_url"))
            }
        }
        if (out.isEmpty()) invalidMedia()
        val usage = (r["usageMetadata"] as? JsonObject)?.let {
            ModelMapping.toUsage(GeminiCodec.decodeUsage(it, UsageCompleteness.COMPLETE))
        } ?: MediaUsage.reported(r,null,true).tokens
        return ImageResult(out.filterIsInstance<MediaOutput.File>().map { it.file },usage,outputs=out)
    }
}
