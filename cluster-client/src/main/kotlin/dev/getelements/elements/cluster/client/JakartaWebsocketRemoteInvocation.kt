package dev.getelements.elements.cluster.client

import dev.getelements.elements.cluster.common.dto.InvocationErrorEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope.Mode
import dev.getelements.elements.sdk.cluster.remote.InvocationErrorConsumer
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationError
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationResult
import dev.getelements.elements.sdk.model.exception.InternalException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/**
 * Per-call state for a single remote invocation multiplexed over a shared WebSocket session.
 *
 * Completion is signaled with [java.util.concurrent.CompletableFuture]s rather than a shared lock:
 * [syncResult] carries the synchronous return, and each entry of [asyncFutures] corresponds to one
 * {@code @ResultHandler} parameter, completing when that handler fires. Writers (the WebSocket
 * container threads delivering frames) only ever complete futures — no locks are held across
 * suspension or blocking waits, so a slow consumer can never deadlock a delivery thread.
 */
class JakartaWebsocketRemoteInvocation(
    val id: String,
    private val asyncInvocationResultConsumerList: List<Consumer<InvocationResult>?>,
    private val asyncInvocationErrorConsumer: InvocationErrorConsumer
) : RemoteInvocationState {

    private val syncResult: CompletableFuture<InvocationResultEnvelope> = CompletableFuture()

    private val asyncFutures: List<CompletableFuture<InvocationResultEnvelope>> =
        List(asyncInvocationResultConsumerList.size) { CompletableFuture() }

    /** Indices of real {@code @ResultHandler} slots — the only ones the server will deliver. */
    private val expectedAsyncIndices: List<Int> =
        asyncInvocationResultConsumerList.indices.filter { asyncInvocationResultConsumerList[it] != null }

    private val failure: AtomicReference<Throwable?> = AtomicReference()

    /**
     * The completion stage resolved when the invocation finishes: successfully once the sync
     * result (if any was expected) has arrived and every registered async handler has fired, or
     * exceptionally on the first error, transport failure, or cancellation.
     */
    val completion: CompletionStage<Any> = buildCompletion()

    private fun buildCompletion(): CompletionStage<Any> {

        val expectedFutures = expectedAsyncIndices.map { asyncFutures[it] }
        val allAsync = CompletableFuture.allOf(*expectedFutures.toTypedArray())

        val awaited = when {
            // No @ResultHandler parameters: the invocation completes with the sync result alone.
            expectedFutures.isEmpty() -> syncResult
            // Async handlers present: wait for them all, then the sync result carries the return
            // value (the server replies SYNC-mode even for ASYNCHRONOUS dispatch with handlers).
            else -> allAsync.thenCompose { syncResult }
        }

        return awaited.thenApply { envelope ->
            failure.get()?.let { throw it }
            when (envelope.mode) {
                Mode.SYNC -> envelope.payload.result()
                else -> throw InternalException("Final result was not SYNC mode: ${envelope.type}")
            }
        }
    }

    fun send(): CompletableFuture<Any> = completion.toCompletableFuture()

    override fun onError(throwable: Throwable) {        fail(throwable)
    }

    override fun onInvocationError(error: InvocationErrorEnvelope) {
        asyncInvocationErrorConsumer.accept(error.payload)
        fail(error.payload.throwable ?: InternalException("Remote invocation failed."))
    }

    override fun onInvocationResult(result: InvocationResultEnvelope) {

        failure.get()?.let { return }

        when (result.mode) {

            Mode.SYNC -> syncResult.complete(result)

            Mode.ASYNC -> {
                val params = asyncInvocationResultConsumerList.size
                val param = result.param

                when {
                    param < 0 || param >= params ->
                        fail(InternalException("Parameter out of bounds: $param >= $params"))

                    !asyncFutures[param].complete(result) ->
                        fail(InternalException("Duplicate result in async response param:$param"))

                    else -> asyncInvocationResultConsumerList[param]?.accept(result.payload)
                }
            }

        }

    }

    private fun fail(throwable: Throwable) {
        if (!failure.compareAndSet(null, throwable)) return
        syncResult.completeExceptionally(throwable)
        asyncFutures.forEach { it.completeExceptionally(throwable) }
    }

}
