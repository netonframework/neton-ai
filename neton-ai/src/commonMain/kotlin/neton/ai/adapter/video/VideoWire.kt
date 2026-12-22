@file:OptIn(neton.ai.ExperimentalNetonAiApi::class)
package neton.ai.adapter.video

import kotlinx.serialization.json.*
import neton.ai.*
import neton.core.http.HttpHeaders
import neton.http.client.*

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.child(key: String) = this[key] as? JsonObject ?: JsonObject(emptyMap())
private fun JsonObject.firstItem(key: String) = (this[key] as? JsonArray)?.firstOrNull() as? JsonObject ?: JsonObject(emptyMap())

/** Only normalized input fields cross protocols. Never forward the caller's auth or callback URL. */
@neton.ai.ExperimentalNetonAiApi
class VideoWire(private val protocol: String, private val model: String) {
    init { require(protocol == "video_kling_image" || VideoProtocol.entries.any { it.code == protocol }) }
    private val google = protocol == "video_vertex" || protocol == "video_gemini"
    private val klingPath = if (protocol.endsWith("_image")) "/v1/videos/image2video" else "/v1/videos/text2video"
    private val doubao = "/api/v3/contents/generations/tasks"
    private fun headers(key: String): HttpHeaders {
        require(!key.trimStart().startsWith("{"))
        require('|' !in key || protocol.startsWith("video_kling"))
        return HttpHeaders.from(when (protocol) {
            "video_kling", "video_kling_image" -> mapOf("Authorization" to "Bearer ${VideoAuth.kling(key)}")
            "video_gemini" -> mapOf("x-goog-api-key" to key)
            "video_ali" -> mapOf("Authorization" to "Bearer $key", "X-DashScope-Async" to "enable")
            "video_vidu" -> mapOf("Authorization" to "Token $key")
            else -> mapOf("Authorization" to "Bearer $key")
        })
    }

    private fun post(base: String, path: String, key: String, body: String): HttpClientRequest {
        if (protocol == "video_jimeng" && '|' in key) {
            val query = path.substringAfter('?')
            return HttpClientRequest(HttpClientMethod.Post, "$base/?$query",
                HttpHeaders.from(VideoAuth.jimeng(key, base, query, body)), HttpClientBody.Json(body))
        }
        return HttpClientRequest(HttpClientMethod.Post, base + path, headers(key), HttpClientBody.Json(body))
    }

    private fun googleImage(image: String) = buildJsonObject {
        require(image.startsWith("data:image/") && ";base64," in image)
        put("mimeType", image.substringAfter("data:").substringBefore(';'))
        put("bytesBase64Encoded", image.substringAfter(','))
    }

    fun submit(base: String, key: String, obj: JsonObject): HttpClientRequest {
        val input = VideoInputs(obj)
        val images = input.items
        val image = images.firstOrNull()
        val refs = input.references
        require(images.size <= 2 || refs || protocol == "video_jimeng")
        if (refs) require(google || protocol in setOf("video_jimeng","video_doubao","video_vidu","video_ali"))
        if (google && refs) require(images.size <= 3)
        if (protocol == "video_vidu" && refs) require(images.size <= 7)
        val prompt = obj.text("prompt").orEmpty()
        require(prompt.isNotBlank() || !image.isNullOrBlank())
        val size = obj.text("size")
        require(size == null || size.matches(Regex("[1-9][0-9]{0,4}x[1-9][0-9]{0,4}")))
        val resolution = size?.split('x')?.map { it.toInt() }?.minOrNull()?.let { "${it}p" }
        val ratio = obj.text("aspect_ratio") ?: when (size) {
            "1280x720", "1920x1080" -> "16:9"
            "720x1280", "1080x1920" -> "9:16"
            else -> null
        }
        val duration = obj.text("seconds")?.toInt()
        val path = when (protocol) {
            "video_ali" -> "/api/v1/services/aigc/video-generation/video-synthesis"
            "video_doubao" -> doubao
            "video_kling", "video_kling_image" -> klingPath
            "video_vidu" -> "/ent/v2/" + when {
                refs -> "reference2video"
                input.pair -> "start-end2video"
                image != null -> "img2video"
                else -> "text2video"
            }
            "video_hailuo" -> "/v1/video_generation"
            "video_jimeng" -> "/jimeng/?Action=CVSync2AsyncSubmitTask&Version=2022-08-31"
            "video_vertex" -> {
                require(model.matches(Regex("[A-Za-z0-9_.-]+")))
                "/publishers/google/models/$model:predictLongRunning"
            }
            "video_gemini" -> {
                require(model.matches(Regex("[A-Za-z0-9_.-]+")))
                "/v1beta/models/$model:predictLongRunning"
            }
            else -> error("unsupported protocol")
        }
        val body = buildJsonObject {
            if (!google && protocol != "video_jimeng") put(if (protocol.startsWith("video_kling")) "model_name" else "model", model)
            when (protocol) {
                "video_ali" -> {
                    putJsonObject("input") {
                        put("prompt", prompt)
                        when {
                            model.startsWith("wan2.7-") -> putJsonArray("media") {
                                images.forEachIndexed { i, url -> addJsonObject {
                                    put("type", if (refs) "reference_image" else if (i == 0) "first_frame" else "last_frame")
                                    put("url", url)
                                } }
                            }
                            refs -> put("reference_urls", JsonArray(images.map { JsonPrimitive(it) }))
                            input.pair -> { put("first_frame_url", images.first()); put("last_frame_url", images.last()) }
                            image != null -> put("img_url", image)
                        }
                    }
                    putJsonObject("parameters") {
                        duration?.let { put("duration", it) }
                        if (image == null) size?.let { put("size", it.replace('x','*')) }
                        else resolution?.let { put("resolution", it.uppercase()) }
                    }
                }
                "video_doubao" -> {
                    putJsonArray("content") {
                        addJsonObject { put("type", "text"); put("text", prompt) }
                        images.forEachIndexed { i, url -> addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", url) }
                            if (refs || input.pair) put("role", if (refs) "reference_image" else if (i == 0) "first_frame" else "last_frame")
                        } }
                    }
                    duration?.let { put("duration", it) }
                    resolution?.let { put("resolution", it) }
                    ratio?.let { put("ratio", it) }
                }
                "video_jimeng" -> {
                    put("req_key", model)
                    put("prompt", prompt)
                    put("aspect_ratio", ratio ?: "16:9")
                    require(duration == null || duration in setOf(5, 10))
                    put("frames", (duration ?: 5) * 24 + 1)
                    if (image != null) {
                        val binary = image.startsWith("data:")
                        require(images.all { it.startsWith("data:") == binary })
                        putJsonArray(if (binary) "binary_data_base64" else "image_urls") {
                            images.forEach { add(if (binary) it.substringAfter(";base64,") else it) }
                        }
                    }
                    obj["seed"]?.let { put("seed", it) }
                }
                "video_gemini", "video_vertex" -> {
                    putJsonArray("instances") {
                        addJsonObject {
                            put("prompt", prompt)
                            if (refs) putJsonArray("referenceImages") {
                                images.forEach { addJsonObject {
                                    put("referenceType", "asset")
                                    put("image", googleImage(it))
                                } }
                            } else if (image != null) {
                                put("image", googleImage(image))
                                if (input.pair) put("lastFrame", googleImage(images.last()))
                            }
                        }
                    }
                    putJsonObject("parameters") {
                        duration?.let { put("durationSeconds", it) }
                        ratio?.let { put("aspectRatio", it) }
                        resolution?.let { put("resolution", it) }
                    }
                }
                "video_kling", "video_kling_image" -> {
                    put("prompt", prompt)
                    image?.let { put("image", it.substringAfter(";base64,")) }
                    if (input.pair) put("image_tail", images.last().substringAfter(";base64,"))
                    for (field in listOf("negative_prompt","mode","cfg_scale","static_mask","dynamic_masks","camera_control","external_task_id"))
                        obj[field]?.let { put(field, it) }
                    obj["sound"]?.let {
                        require(it == JsonPrimitive("on") || it == JsonPrimitive("off"))
                        put("sound", it)
                    }
                    obj["voice_list"]?.let { voices ->
                        require(obj.text("sound") == "on" && voices.jsonArray.size in 1..2)
                        require(voices.jsonArray.all { v ->
                            val id = v.jsonObject["voice_id"] as? JsonPrimitive
                            v.jsonObject.size == 1 && id != null && id.isString && id.content.isNotBlank()
                        })
                        put("voice_list", voices)
                    }
                    duration?.let { put("duration", it.toString()) }
                    ratio?.let { put("aspect_ratio", it) }
                }
                else -> {
                    put("prompt", prompt)
                    duration?.let { put("duration", it) }
                    if (protocol == "video_vidu") {
                        if (images.isNotEmpty()) putJsonArray("images") { images.forEach { add(it) } }
                        resolution?.let { put("resolution", it) }
                    } else {
                        image?.let { put("first_frame_image", it) }
                        if (input.pair) put("last_frame_image", images.last())
                        resolution?.let { put("resolution", it.uppercase()) }
                    }
                }
            }
        }
        return post(base, path, key, body.toString())
    }

    private fun validateId(remote: String) {
        if (google) {
            require(id(buildJsonObject { put("name", remote) }) == remote)
            if (protocol == "video_vertex") require(model.matches(Regex("[A-Za-z0-9_.-]+")))
        } else require(remote.matches(Regex("[A-Za-z0-9_-]{1,256}")))
    }

    fun id(json: JsonObject): String = requireNotNull(when (protocol) {
        "video_ali" -> json.child("output").text("task_id")
        "video_vidu", "video_hailuo" -> json.text("task_id")
        "video_kling", "video_kling_image", "video_jimeng" -> json.child("data").text("task_id")
        "video_vertex" -> json.text("name")?.also {
            require(it.matches(Regex("projects/[A-Za-z0-9_-]+/locations/[A-Za-z0-9_-]+/publishers/google/models/[A-Za-z0-9_.-]+/operations/[A-Za-z0-9_-]+")))
        }
        "video_gemini" -> json.text("name")?.also {
            require(it.matches(Regex("(models/[A-Za-z0-9_.-]+/)?operations/[A-Za-z0-9_-]+")))
        }
        else -> json.text("id")
    })

    suspend fun poll(http: HttpClient, base: String, key: String, remote: String): RemoteVideo {
        validateId(remote)
        suspend fun get(path: String): JsonObject {
            val r = http.request(HttpClientRequest(HttpClientMethod.Get, base + path, headers(key)))
            videoStatus(r.statusCode)
            return Json.parseToJsonElement(r.body).jsonObject
        }
        if (protocol in setOf("video_jimeng","video_vertex")) {
            val path = if (protocol == "video_jimeng") "/jimeng/?Action=CVSync2AsyncGetResult&Version=2022-08-31"
                else "/publishers/google/models/$model:fetchPredictOperation"
            val body = buildJsonObject {
                if (protocol == "video_vertex") put("operationName", remote)
                else { put("req_key", model); put("task_id", remote) }
            }
            val response = http.request(post(base, path, key, body.toString()))
            videoStatus(response.statusCode)
            return decode(remote, Json.parseToJsonElement(response.body).jsonObject)
        }
        val path = when (protocol) {
            "video_ali" -> "/api/v1/tasks/$remote"
            "video_doubao" -> "$doubao/$remote"
            "video_kling", "video_kling_image" -> "$klingPath/$remote"
            "video_vidu" -> "/ent/v2/tasks/$remote/creations"
            "video_hailuo" -> "/v1/query/video_generation?task_id=$remote"
            "video_gemini" -> "/v1beta/$remote"
            else -> error("unsupported protocol")
        }
        val response = get(path)
        val result = decode(remote, response)
        if (protocol != "video_hailuo" || result.status != VideoStatus.Succeeded) return result
        val file = requireNotNull(response.text("file_id"))
        require(file.matches(Regex("[A-Za-z0-9_-]+")))
        return result.copy(url = get("/v1/files/retrieve?file_id=$file").child("file").text("download_url"))
    }

    fun decode(remote: String, obj: JsonObject): RemoteVideo {
        if ((protocol != "video_vidu" || "task_id" in obj) && (protocol != "video_jimeng" || "task_id" in obj.child("data"))) require(id(obj) == remote)
        val data = when (protocol) {
            "video_ali" -> obj.child("output")
            "video_kling", "video_kling_image", "video_jimeng" -> obj.child("data")
            else -> obj
        }
        val state = if (google) when {
            "error" in obj -> "failed"
            obj.text("done") == "true" -> "completed"
            else -> "running"
        } else data.text("task_status") ?: data.text("status") ?: data.text("state")
        val status = when (state?.lowercase()) {
            "in_queue", "pending", "created", "queueing", "queued", "submitted", "preparing" -> VideoStatus.Queued
            "running", "generating", "processing", "in_progress" -> VideoStatus.Running
            "done", "succeed", "success", "succeeded", "completed" -> VideoStatus.Succeeded
            "fail", "failed", "expired" -> VideoStatus.Failed
            "canceled", "cancelled" -> VideoStatus.Cancelled
            else -> error("unknown task state")
        }
        val clip = data.child("task_result").firstItem("videos")
        val url = when (protocol) {
            "video_jimeng", "video_ali" -> data.text("video_url")
            "video_vertex" -> obj.child("response").firstItem("videos").text("uri")
            "video_doubao" -> data.child("content").text("video_url")
            "video_vidu" -> data.firstItem("creations").text("url")
            "video_gemini" -> obj.child("response").child("generateVideoResponse").firstItem("generatedSamples").child("video").text("uri")
                ?: obj.child("response").child("generateVideoResponse").firstItem("generatedVideos").child("video").text("uri")
            else -> clip.text("url")
        }
        val seconds = obj.child("usage").text("video_seconds") ?: obj.child("usage").text("duration") ?: data.text("duration") ?: clip.text("duration")
        val inline = if (protocol == "video_vertex" && status == VideoStatus.Succeeded) {
            val response = obj.child("response")
            (response.firstItem("videos").text("bytesBase64Encoded") ?: response.text("bytesBase64Encoded"))
                ?.let { kotlin.io.encoding.Base64.decode(it) }?.takeIf { it.isNotEmpty() }
        } else null
        val duration = seconds?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
        return RemoteVideo(status, data.text("progress")?.toIntOrNull(), duration, url, inline,
            MediaUsage.reported(obj, duration, status == VideoStatus.Succeeded))
    }
}

@neton.ai.ExperimentalNetonAiApi
data class RemoteVideo(val status: VideoStatus, val progress: Int?, val seconds: Double?, val url: String?, val inline: ByteArray? = null,
    val usage: MediaUsage = MediaUsage(videoSeconds = seconds)) {
    override fun toString() = "RemoteVideo(status=$status)"
}
