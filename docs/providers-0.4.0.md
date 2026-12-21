# neton-ai 0.4.0 接入指南

本地源码候选版，使用 Kotlin 2.5.0、Neton 1.2.0-beta.1。调用方继续显式选择
`ExperimentalNetonAiApi`，升级后重新编译所有 Native 消费者。自定义遥测如果穷举
`AiOperation`，需处理 Compact 和 Moderate。保留 [0.3.0 视频接口](media-0.3.0.md)。

## 选择 Provider

沿用 [Vercel AI SDK 的模型选择方式](https://ai-sdk.dev/docs/ai-sdk-core/image-generation)，
业务层传模型 ID，Provider 负责地址、认证、请求和响应转换。与本地 new-api 对照时，按实际出站协议区分能力。
下表只描述 SDK。网关仍然负责暴露路由、渠道授权、定价、额度与结算。

| 注册类 | 语言模型 | 图片 |
| --- | --- | --- |
| OpenAiCompatibleProvider | 兼容 Chat，可选 Responses | 兼容生成、编辑 |
| AnthropicProvider | Messages | 无 |
| GeminiProvider | generateContent、流式 | Gemini 生成、编辑，Imagen 生成 |
| VertexProvider | Google 或 anthropic=true 选择 Claude | Google 模式同 Gemini |
| BedrockProvider | 默认 Converse，converse=false 走 Claude InvokeModel，SigV4 和事件流 | 无 |
| AzureProvider | Azure OpenAI 部署路径和 api-version | 部署图片生成 |
| OllamaProvider | 原生 /api/chat，NDJSON、工具、思考内容和尾包用量 | 无 |
| VendorProvider | 下列 15 个 Chat 兼容预设 | 其中六家支持下表协议 |

```kotlin
val ai = AiClient.create {
    provider(VendorProvider("cn", Vendor.Qwen, http, key))
    routing { defaultModel = "cn:qwen-plus" }
}
val reply = ai.generate {
    user("解释这段代码")
    reasoning = AiReasoning.High
    reasoningBudgetTokens = 2048
}
val images = ai.generateImage(ImageRequest(AiModelId("cn", imageModel), "山间日出"))
```

VendorProvider 的 baseUrl 填服务根地址，不附加 /v1。另九个预设为 DeepSeek、Kimi、
OpenRouter、Groq、Together、Fireworks、Mistral、Ollama 和 Vllm。
Vendor.Ollama 走兼容路径。原生 OllamaProvider 默认访问 localhost:11434。
Azure 使用部署名。Vertex 接受临时令牌或服务账号 JSON，按项目与地区构造路径。
各实例使用独立 ID，凭据由宿主注入，避免记录请求正文、签名链接和密钥。

| 图片厂商 | 接口与结果 | 输入图片 |
| --- | --- | --- |
| Qwen | DashScope 同步 multimodal-generation，读取 message.content 或 results | 支持 |
| Doubao | Ark v3，data | 支持 |
| SiliconFlow | images/generations，images | 支持 |
| GLM | 智谱 v4，data | 无 |
| MiniMax | image_generation，image_urls 或 image_base64 | 无 |
| XAI | images/generations，data | 无 |

Google 根据 imagen- 前缀选择 predict，其余调用 generateContent。读取 outputs 保持 URL 和文件顺序，
SDK 不自动下载链接。新增图片协议只覆盖同步调用，不支持遮罩、旧版 Wan 异步任务或任意透传参数。
具体模型支持的张数、尺寸和编辑能力以实际开通的模型为准。付费提交超时后先核查任务状态，避免重复提交。

## 压缩与审核

在支持对应路径的 OpenAiCompatibleProvider 上调用。完整示例见
[Providers.kt](../examples/neton-ai-sample/src/commonMain/kotlin/neton/ai/sample/Providers.kt)。

```kotlin
val decision = ai.moderate(ModerationRequest(moderator, text))
if (!decision.flagged) {
    val compacted = ai.compact(CompactRequest(chat, previousResponseId = responseId))
    saveInput(compacted.output)
}
```

[Responses Compact](https://developers.openai.com/api/reference/resources/responses/methods/compact)
使用 POST /responses/compact，提供非空字符串、输入项数组或上次响应 ID。
保存完整 output 数组，后续作为 Responses 的 input，保留顺序和加密项，避免转换成普通聊天文本。
raw 可能含用户数据。Compact 和 Moderate 均为独立非流式操作，不自动重发。

POST /moderations 接受文本、文本批次及图文组合。图片使用 HTTPS URL 或 MediaSource.Bytes。
文本批次逐项对应，混合输入按上游返回的判定读取。flagged 汇总任一命中，
results 保留类别、分数及适用输入类型。空结果、文本数量不符或无效分数会报错。
上游异常不能视为审核通过。缺失用量按未知处理，不据此推算零成本。

## 思考与缓存

- Qwen、SiliconFlow 转换为 enable_thinking 和 thinking_budget。DeepSeek、Kimi、GLM、Doubao
  使用 thinking.type，DeepSeek 保留 high/max。OpenRouter 选择 reasoning.effort 或 max_tokens。
  Ollama 原生使用 think。显式关闭用 AiReasoning.None。省略配置保留厂商默认行为。
- 在 generate 或 stream 的构建器中按注册 ID 调用 promptCache。例如
  `promptCache("oai", PromptCache.OpenAI("tenant-prefix", "24h"))` 也可使用 in_memory 或省略保留时间。
- `PromptCache.Anthropic("1h", systemOnly = true)` 需要 instructions，标记最后一个系统块。
  默认是顶层 ephemeral，TTL 可选 5m、1h。Gemini 使用
  `PromptCache.Gemini("cachedContents/id")` 引用已有资源，应用自行创建并管理有效期。
- 缓存策略不保证命中。按租户隔离缓存键，根据响应中实际报告的用量计费。
  不为不支持对应策略的模型设置参数。

## 离线验证

运行 `./gradlew :neton-ai:macosArm64Test :neton-ai:checkProtocolLayering :neton-ai:checkKotlinAbi :examples:neton-ai-sample:linkDebugExecutableMacosArm64`，
再执行 `python3 tools/check_contract.py` 和 `python3 -m unittest discover -s tools`。
Providers04Test 用脚本化 HTTP 检查路径、请求体、响应、异常和跨字节分片。
这些测试不验证厂商账号权限、线上模型可用性或真实成本。
