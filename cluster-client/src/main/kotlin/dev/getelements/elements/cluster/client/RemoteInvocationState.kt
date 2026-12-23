package dev.getelements.elements.cluster.client

import dev.getelements.elements.cluster.common.dto.InvocationErrorEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationError

/**
 * Per-call state for a single invocation multiplexed over a shared WebSocket session. The
 * [JakartaWebsocketRemoteInvoker] demultiplexes incoming frames to the state object registered
 * under the frame's correlation id. Implementations complete their own futures — no methods here
 * block, so delivery from WebSocket container threads is never stalled by a slow consumer.
 */
interface RemoteInvocationState {

    /**
     * Transport-level failure: the session errored or closed while this invocation was in flight.
     */
    fun onError(throwable: Throwable)

    /**
     * The remote reported an invocation error.
     */
    fun onInvocationError(error: InvocationErrorEnvelope)

    /**
     * The remote delivered an invocation result (sync return or async handler callback).
     */
    fun onInvocationResult(result: InvocationResultEnvelope)

}
