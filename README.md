# Neton AI

Official, optional AI integration for Neton. Source and sample history were extracted
from the framework; `neton.ai` packages and `com.netonstream:neton-ai` coordinates remain.
AI versions no longer follow Framework versions and are not constrained by its BOM.

This source tree targets Framework **1.2.0-beta.1**, Kotlin **2.5.0**
and JVM 17 build tooling. Do not mix arbitrary Kotlin/Native compiler versions.
Upgrading AI alone does not require a framework release.
Legacy `1.0.0-beta26` AI artifacts remain untouched. The independent version is intentionally
lower: declare it explicitly; remove legacy AI dependencies/BOM constraints rather than
relying on Gradle's highest-version conflict resolution. No downgrade is automatic.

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
