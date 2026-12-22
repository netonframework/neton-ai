package neton.ai.adapter

import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import neton.ai.*
import neton.ai.provider.*
import neton.ai.testkit.bodyText
import neton.ai.testkit.jsonResponse
import neton.http.client.HttpClientMethod.*
import neton.http.testkit.ScriptedHttpClient

class WanImagesTest {
    private val file = GeneratedFile(byteArrayOf(1,2),"image/png")
    private fun model(name: String, protocol: ImageProtocol = ImageProtocol.DashScope, http: ScriptedHttpClient = ScriptedHttpClient()) =
        NativeImageModel("p",name,http,"https://test",protocol) { mapOf("Authorization" to "Bearer fixture") }
    private fun options(s: String) = mapOf("p" to Json.parseToJsonElement(s).jsonObject)

    @Test fun automaticPollAndPartialDelivery() = runTest {
        var polls = 0
        val http = ScriptedHttpClient().on(Post,"https://test/api/v1/services/aigc/text2image/image-synthesis") {
            assertEquals("enable",it.headers["X-DashScope-Async"])
            val obj = Json.parseToJsonElement(it.bodyText()!!).jsonObject
            assertEquals(JsonPrimitive("noise"),obj.getValue("input").jsonObject["negative_prompt"])
            assertEquals(JsonPrimitive(2),obj.getValue("parameters").jsonObject["n"])
            jsonResponse(200,"""{"output":{"task_id":"wan-1"}}""")
        }.on(Get,"https://test/api/v1/tasks/wan-1") {
            if (++polls == 1) jsonResponse(200,"""{"output":{"task_id":"wan-1","task_status":"RUNNING"}}""")
            else jsonResponse(200,"""{"output":{"task_id":"wan-1","task_status":"SUCCEEDED","results":[{"code":"Filtered"},{"url":"https://test/image"}]}}""")
        }
        val result = model("wan2.5-t2i-preview",http=http).generate(ImageOptions("hi",2,providerOptions=options("""{"negative_prompt":"noise"}""")))
        assertEquals(1,result.outputs.size)
        assertEquals(3,http.recorded.size)
    }

    @Test fun wanMaskAndModernPaths() {
        val wan = model("wanx2.1-imageedit")
        val edit = ImageOptions("repair",images=listOf(file),mask=file)
        val input = wan.encode(edit).getValue("input").jsonObject
        assertEquals(JsonPrimitive("description_edit_with_mask"),input["function"])
        assertEquals(JsonPrimitive("data:image/png;base64,AQI="),input["mask_image_url"])
        assertContains(wan.path(true),"/image2image/")
        val modern = model("wan2.6-image")
        assertContains(modern.path(true),"/image-generation/")
        assertFalse(modern.asynchronous(false))
        assertTrue(modern.asynchronous(true))
        assertFails { modern.encode(edit) }
        assertFails { wan.encode(edit.copy(images=emptyList())) }
        assertFails { wan.encode(edit.copy(providerOptions=options("""{"strength":2}"""))) }
    }

    @Test fun imagenMaskReferences() {
        val imagen = model("imagen-3.0-capability-001",ImageProtocol.Google)
        val edit = ImageOptions("fill",images=listOf(file),mask=file)
        val body = imagen.encode(edit)
        val refs = body.getValue("instances").jsonArray.single().jsonObject.getValue("referenceImages").jsonArray
        assertEquals(2,refs.size)
        assertContains(refs.last().toString(),"MASK_MODE_USER_PROVIDED")
        assertFails { imagen.encode(edit.copy(mask=null)) }
        assertFails { model("imagen-3",ImageProtocol.Google).encode(edit) }
    }

    @Test fun sequentialBoundAndOptions() {
        val m = model("seedream",ImageProtocol.Doubao)
        val batch = ImageOptions("x",3)
        assertContains(m.encode(batch).toString(), """"max_images":3""")
        assertFails { m.encode(batch.copy(providerOptions=options("""{"sequential_image_generation_options":{"max_images":5}}"""))) }
        assertFails { model("wanx").encode(batch.copy(providerOptions=options("""{"n":9}"""))) }
        assertContains(model("glm",ImageProtocol.Glm).encode(batch.copy(n=1,providerOptions=options("""{"watermark_enabled":false}"""))).toString(),"watermark_enabled")
    }

    @Test fun taskIdentityAndTerminalStates() {
        assertFails { WanImages.pollPath("../x") }
        for ((status,expected) in mapOf("FAILED" to "failed","CANCELED" to "cancelled","PENDING" to "queued")) {
            val r = Json.parseToJsonElement("""{"output":{"task_id":"t","task_status":"$status"}}""").jsonObject
            assertEquals(expected,WanImages.state(r,"t"))
            assertFails { WanImages.state(r,"other") }
        }
    }

    @Test fun aliasesAndAspectRatios() {
        val mini = model("image-01",ImageProtocol.MiniMax)
        val body = mini.encode(ImageOptions("hi",size="1792x1024",providerOptions=options("""{"watermark":false,"response_format":"b64_json"}""")))
        assertEquals(JsonPrimitive("16:9"),body["aspect_ratio"])
        assertEquals(JsonPrimitive(false),body["aigc_watermark"])
        assertEquals(JsonPrimitive("base64"),body["response_format"])
        val glm = model("glm",ImageProtocol.Glm)
        val r = glm.decode(Json.parseToJsonElement("""{"data":[{"image_url":"https://test/1"},{"b64_image":"AQI="}]}""").jsonObject)
        assertIs<MediaOutput.Url>(r.outputs.first())
        assertIs<MediaOutput.File>(r.outputs.last())
    }
}
