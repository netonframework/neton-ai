# Neton AI 0.3.0 media and task guide

Experimental source release line. Kotlin 2.5.0, Neton 1.2.0-beta.1. Recompile consumers, including implementations of AiVideoModel. The public model constructors and interfaces changed. This is a local candidate. No published 0.3.0 artifact is assumed.

The API follows the separate model and provider options design of the [Vercel AI SDK video API](https://ai-sdk.dev/docs/ai-sdk-core/video-generation). For paid work, one submit creates at most one upstream job. There is no automatic submission retry or video fan-out. The caller decides when to create another job.

## Using the client

Use the opt-in annotation in application code. The application owns the supplied Neton HTTP client, its timeout policy, network destinations and shutdown. Use a dedicated provider ID for each credential scope. Keep the registration stable for the lifetime of outstanding tasks. Never include credentials in a saved handle.

```kotlin
@file:OptIn(neton.ai.ExperimentalNetonAiApi::class)

import neton.ai.*
import neton.ai.adapter.video.VideoProtocol
import neton.ai.adapter.video.VideoProvider
import neton.http.client.HttpClient

fun studio(http: HttpClient, endpoint: String, secret: String) = AiClient.create {
    provider(VideoProvider("studio", VideoProtocol.Vidu, http, endpoint, secret,
        limits = mapOf("viduq2" to VideoCapabilities(maxReferences = 3))))
    routing { defaultModel = "studio:viduq2" }
}

suspend fun start(ai: AiClient, first: MediaOutput, last: MediaOutput): VideoJob {
    val model = AiModelId.parse("studio:viduq2")
    val request = videoRequest(model) {
        prompt = "Slow transition from dawn to daytime"
        duration = 5
        firstFrame(first.asSource())
        lastFrame(last.asSource())
    }
    val video = ai.videoModel(model)
    video.capabilities.validate(request)
    return video.submit(request)
}
```

The [compiled sample](../examples/neton-ai-sample/src/commonMain/kotlin/neton/ai/sample/Media.kt) saves the handle immediately. For short-lived applications, use `ai.generateVideo(model) { ... }` or `ai.generateVideo(request, pollIntervalMillis, timeoutMillis)`. The high-level method waits before returning. Use submit when the host must record the remote ID before any wait.

## Input and output

- MediaSource.Bytes wraps a GeneratedFile. MediaSource.Url accepts HTTPS references. No implicit fetch occurs. Converting a MediaOutput with asSource retains the URL or byte source. For edits, ImageRequest.withSources accepts bytes and an optional byte mask. The compatible image endpoint requires a PNG mask.
- Keep the 0.2.0 single image argument or supply ordered VideoImage entries. Never combine the two. First and last frames are positional. Two explicit references stay references. keyframes accepts at least two ordered images. Arbitrary timestamps and subject conditioning are not implemented. Unsupported roles are rejected before submission.
- Compatible multipart supports multiple byte inputs under repeated keyframes or reference_images fields for servers which implement these extensions. A single input_reference can also contain an HTTPS URL or a MediaSource.FileId accepted by that server. Native adapters reject file IDs. No provider is assumed to resolve another provider's ID.
- MediaOutput.File carries bytes and MIME type. MediaOutput.Url is temporary, untrusted data. Do not log or automatically follow it. VideoJob.expiresAtEpochSeconds is available when the compatible server supplies expires_at. Use content only when the adapter advertises it. A native success lacking a usable output needs host review.

## Provider matrix

All endpoints below are HTTPS. The table describes adapter encodings and local bounds. Check the deployed model, regional version and credentials separately. Null capability fields mean unknown. A zero reference limit means disabled. Model limits can narrow native protocol constraints, never enable a missing operation. Model IDs are used as configured, without silent model substitution.

| VideoProtocol | Base and credentials | Input and delivery |
|---|---|---|
| OpenAI | Compatible base including /v1 and Bearer token | Multipart, poll, content stream, remix. Optional cancel and extend |
| Ali | DashScope root and Bearer token | Async header, first/last, reference URLs, wan2.7 media |
| Doubao | Ark root and Bearer token | Typed content roles for frames and references |
| Kling | API root, AK\|SK or short-lived Bearer | Text or first/last image. The chosen path is retained on the handle |
| Vidu | API root and Token | Text, single image, start/end or up to seven references |
| Gemini | API root and API key | Long operations, image bytes, last frame or up to three references |
| Vertex | Base through /v1/projects/PROJECT/locations/REGION | Access token or service account with standard Google token endpoint. Long operations, image bytes, inline video or HTTPS link |
| Hailuo | API root and Bearer token | First/last image, file ID lookup on successful jobs |
| Jimeng | Root with AK\|SK, or Bearer relay under /jimeng/ | 5 or 10 seconds, homogeneous URL or binary arrays. The actual model determines frame semantics |

Kling uses short-lived HS256 JWTs. Jimeng signs the final body and sorted action query for cn-north-1/cv. Requests and polls sign independently. Native adapters reject ad hoc request headers. Use providerOptions keyed by the registered provider ID. Kling accepts negative_prompt, mode, cfg_scale, static_mask, dynamic_masks, camera_control and external_task_id. Jimeng accepts seed. Unsupported native options fail locally. Capabilities describe media roles and task operations, not every vendor parameter. Check each model's aspect ratio and size rules separately.

## Task lifecycle and accounting facts

Persist handle.model.providerId, handle.model.modelName, handle.id and handle.protocol. To resume, reconstruct VideoHandle with all fields and call poll. The default protocol is openai for existing compatible handles. Google operation names use restricted path formats. Kling text and image operations cannot share paths.

AiTaskModel is generic over request, handle and snapshot. watch is a cold Flow that emits the supplied snapshot immediately, then polls until terminal. Collecting again performs more reads. await uses the same logic with a deadline and returns the last snapshot on local timeout. VideoPollingException.latest retains the job after an upstream read error. Coroutine cancellation stops local work only. Remote cancellation is explicit. Failed and cancelled are terminal. Polling a stored handle never resubmits.

For compatible servers, remix sends a child request to /videos/{id}/remix. Opt in to cancellation with videoCancellation and to the optional multipart /videos/{id}/extend convention with videoExtension on OpenAiCompatibleProvider. Both require upstream support. Extension is not enabled on NetonAPI by this SDK change.

MediaUsage retains reported timing, raw usage, service and request metadata where available. AiUsage includes cache reads/writes, reasoning, image and input/output audio tokens. Additional fields include audio duration, input video duration, searches and tool calls. Unknown values remain null. UsageSource distinguishes observed results, provider reports, unknown and host estimates. The SDK never infers actual video duration from the request. Aggregate token completeness is distinct from media delivery. Do not sum polls, log raw usage indiscriminately, or infer procurement cost from usage. The host owns idempotency, pricing, task persistence and settlement.

For gateways that must reserve funds before sending, VideoWire builds native requests and polls using a supplied transport. OpenAiVideoWire handles compatible passthrough and job decoding. The gateway controls credential selection, outbound URL policy and transaction boundaries. Its inbound aliases, customer authentication and public task IDs stay outside the SDK.

## Verification

Run the SDK commands from the repository root on macOS ARM64.

```sh
./gradlew :neton-ai:macosArm64Test :neton-ai:checkProtocolLayering :neton-ai:checkKotlinAbi :examples:neton-ai-sample:linkDebugExecutableMacosArm64
python3 tools/check_contract.py
python3 -m unittest discover -s tools -p 'test_*.py'
```

The [shared contract tests](../neton-ai/src/commonTest/kotlin/neton/ai/adapter/VideoProviderContractTest.kt) use a scripted HTTP client and one fixture per protocol. When adding a provider, add its fixture and call the shared contract. The suite checks one submission, restored handles, terminal snapshots, output types and model isolation. The gateway harness separately verifies actual request signatures using independent local test keys. Neither suite establishes live provider acceptance.
