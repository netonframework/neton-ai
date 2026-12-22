# 原生图片与 Wan 异步任务

适用于 0.4.0 本地源码分支。重新编译 Kotlin/Native 消费者。
VendorProvider.imageModel 返回 NativeImageModel?，仍实现 AiImageModel。
普通调用继续使用 generateImage。需要跨进程恢复时，保存 submit 返回的任务号，
重新构造同模型、同账号的 Provider 后只调用 poll。

```kotlin
val model = requireNotNull(VendorProvider("cn", Vendor.Qwen, http, key).imageModel("wanx2.1-imageedit"))
val request = ImageOptions(
    prompt = "将选中区域更换成蓝天",
    images = listOf(GeneratedFile(photo, "image/png")),
    mask = GeneratedFile(maskBytes, "image/png")
)
val taskId = model.submit(request)
// 持久化 taskId，然后在后续调度周期查询
val task = model.poll(taskId)
val outputs = task.result?.outputs
```

- asynchronous(edit) 按真实模型名和是否编辑选择路径。wanx、wan2.x 旧模型走 text2image 或 image2image。
  wan2.6、wan2.7 文生图和 Qwen Image 保留同步接口。新版 Wan 编辑走 image-generation/generation，
  只使用图片编辑模式。异步请求附 X-DashScope-Async，查询 /api/v1/tasks/{id}，校验返回任务号。
- 状态为 queued、in_progress、completed、failed 或 cancelled。仅完成时返回 ImageResult。
  普通 generate 每两秒轮询一次，最多 120 次。取消本地协程不会取消厂商已受理的任务。
  长任务使用 submit 和 poll。付费操作保持默认 maxRetries=0，网络超时后不要盲目重发。
- [Wanx 遮罩编辑](https://www.alibabacloud.com/help/en/model-studio/wanx-image-edit-api-reference)
  使用 wanx2.1-imageedit、一张原图和 PNG 遮罩，自动选 description_edit_with_mask。
  无遮罩默认 description_edit。其他 function 需与所选任务一致。
  [Wan 2.6](https://www.alibabacloud.com/help/en/model-studio/wan-image-generation-api-reference) 使用 messages，
  不模拟局部重绘。Vertex Imagen 的 imagen-3.0-capability-001 使用原图和遮罩两项 referenceImages，
  默认 EDIT_MODE_INPAINT_INSERT。OpenAI 使用原有 multipart mask。厂商有各自的遮罩语义，
  SDK 原样编码字节，不自动反转黑白或转换 alpha。尺寸、像素和内容由厂商进一步校验。

## 参数速查

ImageOptions.providerOptions 以 Provider 注册 ID 为键。使用通用参数 n、size、seed、aspectRatio、
quality、outputFormat、images、mask 提交公共字段。可用参数随模型不同，未知扩展字段抛出异常。

| 厂商 | 扩展示例 |
|---|---|
| 阿里 | negative_prompt、watermark、prompt_extend、steps、scale、thinking_mode、enable_sequential、bbox_list、color_palette、function、strength、方向扩展比例和草图参数 |
| 智谱 | watermark_enabled、user_id、request_id、sensitive_word_check。兼容 image_url 和 b64_image |
| MiniMax | prompt_optimizer、subject_reference、style、negative_prompt、watermark 转 aigc_watermark，b64_json 转 base64，常见尺寸转换为比例 |
| 豆包 | watermark、guidance_scale、optimize_prompt_options、response_format、tools、output_format。多张时使用连续生成，max_images 绑定 n，输入与输出总计最多 15 张 |
| SiliconFlow | negative_prompt、num_inference_steps、guidance_scale、cfg、image_strength、controlnet_conditioning_scale |
| Gemini / Imagen | imageSize、imageOutputOptions 或 personGeneration、safetySetting、negativePrompt、enhancePrompt、addWatermark、outputOptions、editMode、editConfig 等 |
| xAI / Azure | xAI 使用 resolution、response_format。Azure 支持 background、style、moderation、output_compression、response_format、user |

输出按交付顺序读取 outputs。URL 保留原样，不下载外链或伪造 base64。部分成功只计实际输出。
自动化测试见 WanImagesTest 和 Providers04Test。夹具验证协议，未验证厂商账号权限。
