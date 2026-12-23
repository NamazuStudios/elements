package dev.getelements.elements.cluster.client

import dev.getelements.elements.cluster.common.BinaryPayloadReaderDecoder
import dev.getelements.elements.cluster.common.BinaryPayloadWriterEncoder
import dev.getelements.elements.cluster.common.dto.Envelope
import dev.getelements.elements.cluster.common.dto.Envelope.Type.INSTANCE_METADATA
import dev.getelements.elements.cluster.common.dto.Envelope.Type.INVOCATION_ERROR
import dev.getelements.elements.cluster.common.dto.Envelope.Type.INVOCATION_RESULT
import dev.getelements.elements.cluster.common.dto.InstanceMetadataEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationEnvelope
import dev.getelements.elements.cluster.common.dto.MetadataRequestEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationErrorEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope
import dev.getelements.elements.sdk.Subscription
import dev.getelements.elements.sdk.cluster.remote.AsyncOperation
import dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker
import dev.getelements.elements.sdk.cluster.remote.InvocationErrorConsumer
import dev.getelements.elements.sdk.cluster.remote.RemoteInvoker
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata
import dev.getelements.elements.sdk.cluster.remote.dto.Invocation
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationResult
import dev.getelements.elements.sdk.util.ConcurrentDequePublisher
import dev.getelements.elements.sdk.util.io.PayloadReader
import dev.getelements.elements.sdk.util.io.PayloadWriter
import jakarta.websocket.ClientEndpointConfig
import jakarta.websocket.Decoder
import jakarta.websocket.CloseReason
import jakarta.websocket.DeploymentException
import jakarta.websocket.Endpoint
import jakarta.websocket.EndpointConfig
import jakarta.websocket.Encoder
import jakarta.websocket.MessageHandler
import jakarta.websocket.Session
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiConsumer
import java.util.function.Consumer

/**
 * A {@link RemoteInvoker} which holds one persistent WebSocket session to a remote instance and
 * multiplexes all in-flight invocations over it, correlating responses to calls by the envelope
 * {@code id} (a fresh UUID per invocation).
 *
 * This is a programmatic {@link Endpoint} rather than an annotated endpoint: the
 * {@code jakarta.websocket-client-api} artifact only exposes the {@code Endpoint}-based
 * {@code connectToServer} overloads, and the programmatic style carries no annotation-signature
 * fragility. Frames are decoded by the {@code BinaryPayloadReaderDecoder} declared on the
 * {@link ClusterClientEndpointConfig}; the demultiplexing handler completes per-call futures only,
 * never blocking a container thread.
 */
class JakartaWebsocketRemoteInvoker : Endpoint(), InstanceRemoteInvoker {

    companion object {
        val logger: Logger = LoggerFactory.getLogger(JakartaWebsocketRemoteInvoker::class.java)

        /**
         * User-properties key under which the handshake future is stashed, letting [connect]
         * block until the container confirms the connection (see [onOpen]).
         */
        const val CONNECTED_FUTURE = "dev.getelements.elements.cluster.client.connected.future"
    }

    private val session: AtomicReference<Session> = AtomicReference()

    private val operations: MutableMap<String, RemoteInvocationState> = ConcurrentHashMap()

    private val instanceMetadata = AtomicReference(InstanceMetadata.DEFAULT)

    private val instanceMetadataPublisher =
        ConcurrentDequePublisher<InstanceMetadata>(JakartaWebsocketRemoteInvoker::class.java)

    private val closePublisher = ConcurrentDequePublisher<RemoteInvoker>(JakartaWebsocketRemoteInvoker::class.java)

    /**
     * Dials the remote instance at the supplied address and blocks until the WebSocket handshake
     * completes. The supplied {@code PayloadReader}/{@code PayloadWriter} ride the endpoint
     * config's user properties, where the codec pair finds them in {@code init(EndpointConfig)}.
     *
     * <p>The {@code handshakeHeaders} ride the upgrade request itself — the credential channel for
     * the worker's handshake authentication: a minted session as the
     * {@code Elements-SessionSecret} header and/or an OIDC machine token as
     * {@code Authorization: Bearer}. A worker enforcing the handshake filter rejects an
     * uncredentialed upgrade with HTTP 401 before the socket is accepted.</p>
     *
     * @param address the ws[s]://host[:port][/path] address of the remote instance
     * @param payloadWriter serializes outgoing envelopes
     * @param payloadReader deserializes incoming envelopes
     * @param timeout maximum time to wait for the handshake
     * @param unit the timeout unit
     * @param handshakeHeaders headers added to the HTTP upgrade request
     */
    @JvmOverloads
    fun connect(
        address: String,
        payloadWriter: PayloadWriter,
        payloadReader: PayloadReader,
        timeout: Long,
        unit: TimeUnit,
        handshakeHeaders: Map<String, String> = emptyMap()
    ) {

        val connected = CompletableFuture<Session>()

        val config = ClusterClientEndpointConfig(
            mapOf(
                BinaryPayloadWriterEncoder.PAYLOAD_WRITER to payloadWriter,
                BinaryPayloadReaderDecoder.PAYLOAD_READER to payloadReader,
                CONNECTED_FUTURE to connected
            ),
            handshakeHeaders
        )

        try {
            val container = jakarta.websocket.ContainerProvider.getWebSocketContainer()
            container.connectToServer(this, config, URI.create(address))
            connected.get(timeout, unit)
        } catch (ex: TimeoutException) {
            throw IllegalStateException("Timed out connecting to $address", ex)
        } catch (ex: DeploymentException) {
            throw IllegalStateException("Failed to connect to $address", ex)
        } catch (ex: IOException) {
            throw IllegalStateException("Failed to connect to $address", ex)
        }

    }

    override fun onOpen(session: Session, config: EndpointConfig) {
        this.session.set(session)
        // Match the server's per-frame cap: a result larger than this side's buffer would be
        // rejected by the WebSocket container even though the worker accepted it. The shared
        // wire constant keeps both ends identical.
        session.maxBinaryMessageBufferSize = dev.getelements.elements.cluster.common.Constants.MAX_FRAME_BYTES
        session.addMessageHandler(object : MessageHandler.Whole<Envelope> {
            override fun onMessage(envelope: Envelope) = this@JakartaWebsocketRemoteInvoker.onMessage(envelope)
        })
        // Request current instance metadata: the server's session-open push can arrive before
        // this handler is installed, so the client explicitly asks (METADATA_REQUEST, appended
        // to the wire per the append-only rule).
        try {
            session.getBasicRemote().sendObject(MetadataRequestEnvelope())
        } catch (ex: Exception) {
            logger.warn("Failed to send metadata request on {}", session.id, ex)
        }
        (config.userProperties[CONNECTED_FUTURE] as? CompletableFuture<Session>)?.complete(session)
        logger.debug("Session connected: {}", session.id)
    }

    fun onMessage(envelope: Envelope) {
        when (envelope.type) {
            INVOCATION_ERROR  -> onInvocationError(envelope as InvocationErrorEnvelope)
            INVOCATION_RESULT -> onInvocationResult(envelope as InvocationResultEnvelope)
            INSTANCE_METADATA -> onInstanceMetadata(envelope as InstanceMetadataEnvelope)
            else -> logger.error("Unsupported envelope type {}", envelope.type)
        }
    }

    private fun onInvocationError(envelope: InvocationErrorEnvelope) {
        val operation = operations[envelope.id]
        if (operation == null) logger.error("Unknown invocation id {}", envelope.id)
        operation?.onInvocationError(envelope)
    }

    private fun onInvocationResult(envelope: InvocationResultEnvelope) {
        val operation = operations[envelope.id]
        if (operation == null) logger.error("Unknown invocation id {}", envelope.id)
        operation?.onInvocationResult(envelope)
    }

    private fun onInstanceMetadata(envelope: InstanceMetadataEnvelope) {
        instanceMetadata.set(envelope.payload)
        instanceMetadataPublisher.publish(envelope.payload)
    }

    override fun onError(session: Session, error: Throwable) {
        logger.error("Session error: {}", session.id, error)
        failAllInFlight(IllegalStateException("Remote session error.", error))
    }

    override fun onClose(session: Session, closeReason: CloseReason) {
        logger.debug("Session closed: {} ({})", session.id, closeReason)
        this.session.compareAndSet(session, null)
        failAllInFlight(IllegalStateException("Remote session closed: $closeReason"))
        closePublisher.publish(this)
    }

    private fun failAllInFlight(failure: IllegalStateException) {
        operations.values.forEach { it.onError(failure) }
        operations.clear()
    }

    override fun invokeAsync(
        invocation: Invocation,
        asyncInvocationResultConsumerList: List<Consumer<InvocationResult>>,
        asyncInvocationErrorConsumer: InvocationErrorConsumer
    ): AsyncOperation {

        val id = UUID.randomUUID().toString()
        val session = this.session.get() ?: throw IllegalStateException("Not connected.")

        val operation = JakartaWebsocketAsyncOperation(
            id,
            asyncInvocationResultConsumerList,
            asyncInvocationErrorConsumer
        )

        operations[id] = operation

        try {
            session.asyncRemote.sendObject(InvocationEnvelope(id, invocation))
        } catch (ex: Exception) {
            operations.remove(id)
            throw IllegalStateException("Failed to send invocation $id.", ex)
        }

        operation.completion.toCompletableFuture().whenComplete { _, _ -> operations.remove(id) }

        return operation

    }

    override fun invokeCompletionStage(
        invocation: Invocation,
        asyncInvocationResultConsumerList: List<Consumer<InvocationResult>>,
        asyncInvocationErrorConsumer: InvocationErrorConsumer
    ): CompletionStage<Any> {

        val id = UUID.randomUUID().toString()
        val session = this.session.get() ?: throw IllegalStateException("Not connected.")

        val invocationState = JakartaWebsocketRemoteInvocation(
            id,
            asyncInvocationResultConsumerList,
            asyncInvocationErrorConsumer
        )

        operations[id] = invocationState

        try {
            session.asyncRemote.sendObject(InvocationEnvelope(id, invocation))
        } catch (ex: Exception) {
            operations.remove(id)
            throw IllegalStateException("Failed to send invocation $id.", ex)
        }

        return invocationState.completion.whenComplete { _, _ -> operations.remove(id) }

    }

    override fun getInstanceMetadata(): InstanceMetadata? =
        instanceMetadata.get()

    override fun onMetadataUpdate(onMetadata: Consumer<InstanceMetadata?>?): Subscription? =
        instanceMetadataPublisher.subscribe(onMetadata)

    override fun onMetadataUpdate(onMetadata: BiConsumer<Subscription?, InstanceMetadata?>?): Subscription? =
        instanceMetadataPublisher.subscribe(onMetadata)

    override fun requestInstanceMetadata() {
        val session = this.session.get() ?: return
        try {
            session.getBasicRemote().sendObject(MetadataRequestEnvelope())
        } catch (ex: Exception) {
            logger.warn("Failed to send metadata request on {}", session.id, ex)
        }
    }

    override fun onClose(remoteInvokerConsumer: Consumer<RemoteInvoker>): Subscription =
        closePublisher.subscribe(remoteInvokerConsumer)

    override fun onClose(remoteInvokerBiConsumer: BiConsumer<Subscription, RemoteInvoker>): Subscription =
        closePublisher.subscribe(remoteInvokerBiConsumer)

    override fun close() {
        session.getAndSet(null)?.let { s ->
            runCatching {
                s.close(CloseReason(CloseReason.CloseCodes.GOING_AWAY, "Invoker closed."))
            }
        }
    }

}

/**
 * A [ClientEndpointConfig] which carries the codec dependencies
 * ([BinaryPayloadWriterEncoder.PAYLOAD_WRITER], [BinaryPayloadReaderDecoder.PAYLOAD_READER]) in
 * its user properties. The WebSocket container instantiates encoders/decoders itself via no-arg
 * constructors, so constructor injection is impossible — the user-properties channel is the
 * documented way to hand them their collaborators, and the codec pair reads them in
 * {@code init(EndpointConfig)}.
 *
 * <p>The [handshakeHeaders] ride the HTTP upgrade request via [HandshakeHeaderConfigurator] —
 * the credential channel for the worker's mandatory handshake authentication.</p>
 */
class ClusterClientEndpointConfig(
    userProperties: Map<String, Any>,
    handshakeHeaders: Map<String, String> = emptyMap()
) : ClientEndpointConfig by ClientEndpointConfig.Builder.create()
    .configurator(HandshakeHeaderConfigurator(handshakeHeaders))
    .encoders(listOf<Class<out Encoder>>(BinaryPayloadWriterEncoder::class.java))
    .decoders(listOf<Class<out Decoder>>(BinaryPayloadReaderDecoder::class.java))
    .build() {

    private val properties: MutableMap<String, Any> = HashMap(userProperties)

    override fun getUserProperties(): MutableMap<String, Any> = properties

}

/**
 * Adds the configured headers to the WebSocket upgrade request. The Jakarta client container
 * invokes [beforeRequest] with the mutable header map right before issuing the HTTP upgrade,
 * which is what puts the handshake credential (session secret and/or bearer machine token) in
 * front of the worker's authentication filter — the filter runs before the upgrade and rejects
 * uncredentialed requests with HTTP 401.
 */
class HandshakeHeaderConfigurator(
    private val headers: Map<String, String>
) : ClientEndpointConfig.Configurator() {

    override fun beforeRequest(headers: MutableMap<String, MutableList<String>>) {
        for ((name, value) in this.headers) {
            headers[name] = mutableListOf(value)
        }
    }

}
