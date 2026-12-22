package neton.ai.adapter

import kotlinx.serialization.json.*
import neton.ai.MediaSource
import neton.ai.imageValue
import neton.ai.provider.ImageOptions

/** Shared by direct SDK callers, durable relays and worker recovery. */
@neton.ai.ExperimentalNetonAiApi
object WanImages {
    private const val prefix = "/api/v1/services/aigc/"
    private fun modern(model: String) = model.startsWith("wan2.6") || model.startsWith("wan2.7")
    fun asynchronous(model: String, edit: Boolean) =
        (model.startsWith("wanx") || model.startsWith("wan2.")) && (!modern(model) || edit)

    fun path(model: String, edit: Boolean): String = prefix + when {
        !asynchronous(model, edit) -> "multimodal-generation/generation"
        !edit -> "text2image/image-synthesis"
        modern(model) -> "image-generation/generation"
        else -> "image2image/image-synthesis"
    }

    fun pollPath(id: String): String {
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,256}")))
        return "/api/v1/tasks/$id"
    }

    fun taskId(body: JsonObject): String {
        val id = requireNotNull((body["output"] as? JsonObject)?.get("task_id") as? JsonPrimitive)
        require(id.isString)
        return id.content.also { pollPath(it) }
    }

    fun state(body: JsonObject, id: String): String {
        require(taskId(body) == id)
        return when (body.getValue("output").jsonObject.getValue("task_status").jsonPrimitive.content) {
            "PENDING","QUEUED" -> "queued"
            "RUNNING" -> "in_progress"
            "SUCCEEDED" -> "completed"
            "FAILED" -> "failed"
            "CANCELED","CANCELLED" -> "cancelled"
            else -> throw IllegalArgumentException("unknown image task state")
        }
    }

    internal fun encode(model: String, o: ImageOptions, extra: Map<String,JsonElement>): JsonObject {
        val edit = o.images.isNotEmpty()
        val old = asynchronous(model,edit) && !modern(model)
        val wanx = model.startsWith("wanx2.1-imageedit")
        require(!wanx || o.images.size == 1)
        require(o.mask == null || (wanx && o.mask.mediaType == "image/png"))
        require(!old || o.images.size <= 2)
        require(o.seed == null || o.seed in 0..2147483647L)
        val images = o.images.map { MediaSource.Bytes(it).imageValue() }
        val negative = extra["negative_prompt"]
        val function = extra["function"]?.jsonPrimitive?.content
        require(function == null || wanx)
        extra["strength"]?.let { require(!it.jsonPrimitive.isString && it.jsonPrimitive.double in 0.0..1.0) }
        return buildJsonObject {
            put("model",model)
            putJsonObject("input") {
                if (old) {
                    put("prompt",o.prompt)
                    negative?.let { put("negative_prompt",it) }
                    if (wanx) {
                        val action = function ?: if (o.mask == null) "description_edit" else "description_edit_with_mask"
                        require((action == "description_edit_with_mask") == (o.mask != null))
                        put("function",action)
                        put("base_image_url",images.single())
                        o.mask?.let { put("mask_image_url",MediaSource.Bytes(it).imageValue()) }
                    } else if (edit) putJsonArray("images") { images.forEach { add(it) } }
                } else putJsonArray("messages") { addJsonObject {
                    put("role","user")
                    putJsonArray("content") {
                        images.forEach { uri -> addJsonObject { put("image",uri) } }
                        addJsonObject { put("text",o.prompt) }
                    }
                } }
            }
            putJsonObject("parameters") {
                put("n",o.n)
                o.size?.let { put("size",it.replace('x','*')) }
                o.seed?.let { put("seed",it) }
                if (modern(model) && edit) put("enable_interleave",false)
                extra.forEach { (k,v) ->
                    if (k != "function" && !(old && k == "negative_prompt")) put(k,v)
                }
            }
        }
    }
}

@neton.ai.ExperimentalNetonAiApi
class WanImageTask(val id: String, val state: String, val result: neton.ai.provider.ImageResult?)
