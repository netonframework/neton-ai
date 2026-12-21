package neton.ai.adapter.video

import kotlinx.serialization.json.*

@neton.ai.ExperimentalNetonAiApi
class VideoInputs(obj: JsonObject) {
    val items: List<String>
    val references: Boolean
    val pair: Boolean get() = !references && items.size == 2

    init {
        val name = listOf("image", "input_reference", "images", "keyframes", "reference_images")
            .filter { it in obj }.also { require(it.size <= 1) }.firstOrNull()
        val tail = obj["image_tail"]
        require(tail == null || name == "image" || name == "input_reference")
        val raw = when (name) {
            null -> emptyList()
            "image", "input_reference" -> listOfNotNull(obj[name], tail)
            else -> requireNotNull(obj[name] as? JsonArray).also { require(it.size in 1..9) }
        }
        items = raw.map {
            require(it is JsonPrimitive && it.isString && it.content.isNotBlank())
            it.content
        }
        references = name == "reference_images" || (name == "images" && items.size > 2)
        if (name == "keyframes") require(items.size >= 2)
    }
}
