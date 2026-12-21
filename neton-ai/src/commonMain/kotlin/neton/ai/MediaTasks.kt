package neton.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull

/** A handle is durable application data. Collecting a watch never submits work. */
@neton.ai.ExperimentalNetonAiApi
interface AiTaskModel<Request, Handle, Snapshot> {
    suspend fun submit(request: Request): Snapshot
    suspend fun poll(handle: Handle, headers: Map<String, String> = emptyMap()): Snapshot
    suspend fun cancel(handle: Handle, headers: Map<String, String> = emptyMap()): Snapshot =
        throw UnsupportedOperationException("remote cancellation unavailable")
    fun handleOf(snapshot: Snapshot): Handle
    fun terminal(snapshot: Snapshot): Boolean
    fun pollingFailure(latest: Snapshot, cause: AiException): Throwable = cause

    fun watch(job: Snapshot, pollIntervalMillis: Long = 5000,
              headers: Map<String,String> = emptyMap()): Flow<Snapshot> = flow {
        require(pollIntervalMillis > 0)
        val handle = handleOf(job)
        var latest = job
        emit(latest)
        while (!terminal(latest)) {
            delay(pollIntervalMillis)
            latest = try {
                poll(handle, headers).also { check(handleOf(it) == handle) }
            } catch (e: AiException) {
                throw pollingFailure(latest, e)
            }
            emit(latest)
        }
    }

    suspend fun await(job: Snapshot, pollIntervalMillis: Long = 5000, timeoutMillis: Long = 600000,
                      headers: Map<String,String> = emptyMap()): Snapshot {
        require(pollIntervalMillis > 0 && timeoutMillis > 0)
        var latest = job
        withTimeoutOrNull(timeoutMillis) {
            watch(job, pollIntervalMillis, headers).collect { latest = it }
        }
        return latest
    }
}
