package dev.getelements.elements.cluster.client

import dev.getelements.elements.cluster.common.dto.InvocationErrorEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope.Mode
import dev.getelements.elements.sdk.cluster.remote.AsyncOperation
import dev.getelements.elements.sdk.cluster.remote.InvocationErrorConsumer
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationError
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationResult
import dev.getelements.elements.sdk.model.exception.InternalException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/**
 * Per-call state for a fire-and-forget remote invocation: results arrive exclusively through the
 * {@code @ResultHandler} parameters, errors through the {@code @ErrorHandler} parameter or
 * transport failure. Completion signaling is future-based — see
 * [JakartaWebsocketRemoteInvocation] for the rationale.
 */
class JakartaWebsocketAsyncOperation(
    val id: String,
    private val asyncInvocationResultConsumerList: List<Consumer<InvocationResult>?>,
    private val asyncInvocationErrorConsumer: InvocationErrorConsumer
) : AsyncOperation, RemoteInvocationState {

    companion object {
        val logger: Logger = LoggerFactory.getLogger(JakartaWebsocketAsyncOperation::class.java)
    }

    private val asyncFutures: List<CompletableFuture<InvocationResultEnvelope>> =
        List(asyncInvocationResultConsumerList.size) { CompletableFuture() }

    /** Indices of real {@code @ResultHandler} slots — the only ones the server will deliver. */
    private val expectedAsyncIndices: List<Int> =
        asyncInvocationResultConsumerList.indices.filter { asyncInvocationResultConsumerList[it] != null }

    private val failure: AtomicReference<Throwable?> = AtomicReference()

    /**
     * Resolves when every registered {@code @ResultHandler} has fired, or fails on the first
     * error, transport failure, or unexpected message. No handler slots resolve immediately.
     */
    val completion: CompletionStage<Void> =
        CompletableFuture.allOf(*expectedAsyncIndices.map { asyncFutures[it] }.toTypedArray())
            .thenAccept { failure.get()?.let { throw it } }

    fun send(): CompletableFuture<Void> = completion.toCompletableFuture()

    override fun onError(throwable: Throwable) {
        fail(throwable)
    }

    override fun onInvocationError(error: InvocationErrorEnvelope) {
        asyncInvocationErrorConsumer.accept(error.payload)
        fail(error.payload.throwable ?: InternalException("Remote invocation failed."))
    }

    override fun onInvocationResult(result: InvocationResultEnvelope) {

        failure.get()?.let { return }

        when (result.mode) {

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

            else -> fail(InternalException("Received unexpected message type:${result.type}"))

        }

    }

    private fun fail(throwable: Throwable) {
        if (!failure.compareAndSet(null, throwable)) return
        asyncFutures.forEach { it.completeExceptionally(throwable) }
    }

    @Volatile
    private var canceled: Boolean = false

    override fun cancel() {
        canceled = true
    }

}
