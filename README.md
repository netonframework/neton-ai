# Neton AI

Official, optional AI integration for Neton. Source and sample history were extracted
from the framework; `neton.ai` packages and `com.netonstream:neton-ai` coordinates remain.
AI versions no longer follow Framework versions and are not constrained by its BOM.

The **0.4.0** development tree targets Framework **1.2.0-beta.1**, Kotlin **2.5.0**
and JVM 17 build tooling. Do not mix arbitrary Kotlin/Native compiler versions.
Upgrading AI alone does not require a framework release.
Legacy `1.0.0-beta26` AI artifacts remain untouched. The independent version is intentionally
lower: declare it explicitly; remove legacy AI dependencies/BOM constraints rather than
relying on Gradle's highest-version conflict resolution. No downgrade is automatic.

Published dependency for existing consumers (does not include the 0.3.0 or 0.4.0 APIs below)

```kotlin
implementation("com.netonstream:neton-ai:0.1.0")
```

Canonical specifications: [neton-docs ai.md](https://github.com/netonframework/netonframework.github.io/blob/main/docs/zh-hans/spec/ai.md).
AI contracts remain explicit opt-in APIs, governed by this project's release line.

To verify against an unpublished Framework candidate instead, pin it in
`tools/framework-candidate.json` (revision and green core workflow run) and set `netonVersion`
to that candidate; CI then downloads and verifies the signed candidate:

```sh
python3 tools/framework_candidate.py /absolute/path/to/new-candidate-directory
./gradlew -Pneton.repository=/absolute/path/to/new-candidate-directory/repository :neton-ai:macosArm64Test :neton-ai:checkProtocolLayering
```

Candidates are CI artifacts, not Maven Central releases. AI release staging is blocked while a
candidate pin exists. Without a pin, CI requires `netonVersion` to be published on Maven Central.

Use `linuxX64` or `mingwX64` on those hosts. CI runs actual Native tests and links the
sample on all three, plus a compiled four-target ABI baseline on macOS. Fixtures are
deterministic protocol replays, not certification of live third-party services.

## 0.4.0 providers (experimental, source checkout)

[Wan image jobs, native mask editing and vendor parameters](docs/wan-images.md)

See the [provider matrix and migration guide](docs/providers-0.4.0.md) for native
language and image calls, Responses compaction, moderation, reasoning and prompt caching.
The [compiled sample](examples/neton-ai-sample/src/commonMain/kotlin/neton/ai/sample/Providers.kt)
does not submit paid requests on startup.

## 0.3.0 media SDK (experimental, source checkout)

See the [media provider matrix, migration and task recovery guide](docs/media-0.3.0.md).
Recompile 0.2.0 consumers and retain the protocol field on new video handles.
The following routes apply to the OpenAI-compatible adapter.

The API takes inspiration from Vercel AI SDK [generateImage](https://github.com/vercel/ai/blob/main/packages/ai/src/generate-image/generate-image.ts)
and [generateVideo](https://github.com/vercel/ai/blob/main/packages/ai/src/generate-video/generate-video.ts).
The compatible adapter uses the following wire contract. Check the selected deployment
and model before use. The SDK does not enable routes on an existing gateway.

| Operation | Relative to the configured base URL | Behavior |
| --- | --- | --- |
| Generate images | POST `/images/generations` | JSON, supports `n`, size or aspect ratio, quality, format and seed where accepted |
| Edit images | POST `/images/edits` | Multipart `image` or repeated `image[]`, optional PNG mask |
| Submit video | POST `/videos` | Multipart prompt, optional `input_reference`, seconds, size or aspect ratio, fps and seed |
| Read job | GET `/videos/{id}` | JSON snapshot bound to the requested model and task ID |
| Retrieve video | GET `/videos/{id}/content` | Cold byte flow, one GET per collection |
| Cancel video | POST `/videos/{id}/cancel` | Optional gateway extension, requires `videoCancellation = true` in `openAiCompatible` and a job snapshot response |

See [the compiled media example](examples/neton-ai-sample/src/commonMain/kotlin/neton/ai/sample/Media.kt).
Supply an `AiClient` configured as below and select enabled model IDs.

```kotlin
val result = ai.generateImage(ImageRequest(imageModelId, "A lighthouse", n = 2))
for (output in result.outputs) {
    when (output) {
        is MediaOutput.File -> storeBytes(output.file.bytes)
        is MediaOutput.Url -> storeReference(output.url)
    }
}
val job = ai.generateVideo(VideoRequest(videoModelId, "Waves breaking on rocks", duration = 4))
if (!job.status.terminal) saveForLater(job.handle)
```

- `ai.imageModel(id)` exposes adapter limits and editing support. `ai.videoModel(id)`
  exposes remote cancellation support. These local hints do not query account permissions.
  Unsupported routes can still fail. The compatible adapter accepts PNG, JPEG and WebP inputs.
  Use `providerOptions` keyed by provider ID for additional fields.
- `outputs` preserves wire order. `images` and `image` expose inline bytes only.
  For URL-only responses use `outputs`. Treat signed HTTPS links as sensitive, untrusted
  and temporary. The SDK never downloads them or forwards credentials to them.
- Each video submission requests one job. Use `submit` and persist the handle before waiting
  when recovery matters. Resume with `video.poll(VideoHandle(modelId, savedId, savedProtocol))`.
  Compatible requests may reapply headers. Ordinary IDs accept 1–256 ASCII letters,
  digits, underscores or hyphens. Google operation names use validated paths. Retry a failed read using `VideoPollingException.latest`.
  Do not blindly resubmit when the original POST outcome is unknown.
- `await` checks every 5 seconds by default. Its 10-minute local timeout returns the
  last snapshot. Coroutine cancellation propagates without remote cancellation.
  Check `Succeeded`, `Failed` or `Cancelled` explicitly. A successful job without a URL
  uses `content`. A running job does not imply delivery.
- Image `mediaUsage` counts received results and video `usage` reports snapshots.
  Never sum repeated polls. Video seconds use reported `usage.video_seconds` or the
  completed job's `seconds`. Missing counts remain unknown. These observations do
  not establish supplier cost. Persistence, reconciliation, pricing, settlement and
  application-level queues remain outside the SDK and protocol IR.

### Migration from 0.1.0

Recompile Native consumers. Public constructors changed and exhaustive `AiOperation`
branches must handle `Video`. Image generation now defaults to zero retries (previously
two) to avoid duplicate paid submissions. Set `maxRetries` explicitly only when safe.
Image batches respect the adapter limit and run up to four calls concurrently by
default (`maxParallelCalls`). A batch failure can occur after other calls succeeded.
A count mismatch on a nonempty result produces a warning.

## NetonAPI and function calling (source checkout)

The new APIs below require this revision. Recompile Native consumers against the updated
`AiRequest` constructor. The published 0.1.0 artifact is not evidence of these changes.

```kotlin
val ai = AiClient.create {
    httpClient = http
    providers { netonApi(apiKey = serverKey) }
    routing { defaultModel = "netonapi:$enabledModel" }
}
```

Choose a model enabled for the gateway account. The default base URL is
`https://api.neton.cloud/v1`. For a self-hosted gateway supply an HTTPS `baseUrl` ending
in `/v1`. Set `api = "responses"` for the Responses endpoint. The default is Chat
Completions. Tool support varies by upstream model and route. Close the client and
the caller-owned HTTP transport at shutdown.

To run the read-only sample on Apple Silicon, set `NETON_API_KEY`, `NETON_API_MODEL`
and optionally `NETON_API_BASE_URL` in the process environment. With these settings
the sample uses NetonAPI exclusively. It checks that the model calls a local test
function once and returns its value in a second step. Live calls can incur charges.

```sh
./gradlew :examples:neton-ai-sample:linkDebugExecutableMacosArm64
examples/neton-ai-sample/build/bin/macosArm64/debugExecutable/neton-ai-sample.kexe
```

### Tool controls

- Set `maxToolCalls` to cap client-side tool requests per generate or stream call.
  Null preserves the previous behavior. Zero disallows local tool batches.
  Every local call in an eligible batch counts, including invalid requests and
  pending approvals. An oversized batch fails before any executor in that batch runs.
  Earlier completed steps are not rolled back.
- Approved calls resumed from history count toward the new request's limit. Duplicate
  decisions for a pending tool call fail before execution. Once approval results are
  appended, a provider failure cannot restart the run against another model.
- Keep `stopWhen(AiStopCondition.stepCount(3))` and `toolCallConcurrency = 1` separate
  from the total call limit. None of these protects against replay across independent
  requests. Applications own durable idempotency and confirmation of writes.
  Provider-hosted tools run upstream and are outside local approval and count limits.

### SDK comparison and follow-up

| Reference | Current behavior | Follow-up |
|---|---|---|
| [Vercel AI SDK tools](https://ai-sdk.dev/docs/ai-sdk-core/tools-and-tool-calling) | Use request-level toolApproval and explicit authorizer checks. The per-tool needsApproval hook remains available for compatibility. | Test policy changes between pause and resume. Keep provider-hosted tools out of local-only workflows. |
| [LangChain middleware](https://docs.langchain.com/oss/python/langchain/middleware/built-in) | Request-wide call cap before batched execution. | Evaluate per-tool limits. Keep cross-turn budgets in the application ledger. |
| [OpenAI Agents SDK tools](https://openai.github.io/openai-agents-python/tools/) | Local timeouts return an error result to the model. | Consider opt-in termination on timeout for non-repeatable tools, with explicit reconciliation by the caller. |

## Release procedure

1. Review `aiVersion`, framework compatibility, API/ABI changes and release notes; commit
   and wait for AI CI on that exact main SHA. Never change `netonVersion` merely to match AI.
2. Configure the GitHub `release` environment with required reviewers and secrets
   `SIGNING_KEY` (armored PGP private key), `SIGNING_PASSWORD`, and `CENTRAL_TOKEN`
   (Central user token encoded as required by its API). Never commit credentials.
3. Explicitly dispatch `Stage AI release for Central validation` with the committed AI
   version. It builds signed artifacts and a SHA manifest and submits USER_MANAGED staging.
4. Inspect Central validation, signatures, dependencies and staged consumer acceptance.
   A maintainer separately authorizes publication in Central; staging is not publication.
5. After publication, independently resolve from Maven Central and rerun sample acceptance,
   then create the corresponding release/tag. Do not claim these steps occurred from CI alone.

No automatic tag-triggered publication, framework release or mutable latest dependency is used.
Central staging semantics follow the [official Publisher API](https://central.sonatype.org/publish/publish-portal-api/).
