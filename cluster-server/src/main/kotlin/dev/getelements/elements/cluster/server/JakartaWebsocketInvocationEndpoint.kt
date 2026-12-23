package dev.getelements.elements.cluster.server

import dev.getelements.elements.cluster.common.BinaryPayloadReaderDecoder
import dev.getelements.elements.cluster.common.BinaryPayloadWriterEncoder
import dev.getelements.elements.cluster.common.dto.Envelope
import dev.getelements.elements.cluster.common.dto.Envelope.Type.INVOCATION
import dev.getelements.elements.cluster.common.dto.Envelope.Type.METADATA_REQUEST
import dev.getelements.elements.cluster.common.dto.InvocationEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationErrorEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope
import dev.getelements.elements.cluster.common.dto.MetadataRequestEnvelope
import dev.getelements.elements.cluster.common.dto.InvocationResultEnvelope.Mode
import dev.getelements.elements.cluster.server.Constants.INVOCATION_DISPATCHER
import dev.getelements.elements.sdk.cluster.remote.RemoteInvocationDispatcher
import dev.getelements.elements.sdk.cluster.remote.RemoteInvocationDispatcher.ResultAsyncHandler
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationError
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationResult
import jakarta.websocket.CloseReason
import jakarta.websocket.EncodeException
import jakarta.websocket.OnClose
import jakarta.websocket.EndpointConfig
import jakarta.websocket.OnError
import jakarta.websocket.OnMessage
import jakarta.websocket.OnOpen
import jakarta.websocket.Session
import jakarta.websocket.server.ServerEndpoint
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Serves incoming cluster invocations over a WebSocket session. Frames arrive as binary
 * [Envelope]s (decoded by [BinaryPayloadReaderDecoder], whose `PayloadReader` and the
 * [RemoteInvocationDispatcher] itself are supplied via the endpoint config's user properties — see
 * [ClusterServerEndpointConfig]).
 *
 * Production registration is programmatic (a `ServerEndpointConfig` built at bootstrap in
 * `deployment-jetty`), because a bare annotation-scanned endpoint offers no way to inject the
 * dispatcher and codec dependencies.
 */
@ServerEndpoint(
    value = Constants.ENDPOINT_PATH,
    encoders = [BinaryPayloadWriterEncoder::class],
    decoders = [BinaryPayloadReaderDecoder::class]
)
class JakartaWebsocketInvocationEndpoint() {

    companion object {
        val logger: Logger = LoggerFactory.getLogger(JakartaWebsocketInvocationEndpoint::class.java)
    }

    lateinit var dispatcher: RemoteInvocationDispatcher

    /**
     * The instance's metadata service, injected via user properties alongside the dispatcher. On
     * attach the current [InstanceMetadata] is pushed to the peer; thereafter the service pushes
     * on every change. Optional: a node may serve the endpoint without metadata publication
     * (e.g. bare transport tests) — the peer then routes without metadata.
     */
    var instanceMetadataService: StandardClusterInstanceMetadataService? = null

    @OnOpen
    fun onOpen(session: Session, config: EndpointConfig) {
        dispatcher = requireNotNull(config.userProperties[INVOCATION_DISPATCHER] as? RemoteInvocationDispatcher) {
            "Missing $INVOCATION_DISPATCHER in endpoint user properties. Register this endpoint " +
            "programmatically with a ClusterServerEndpointConfig."
        }
        instanceMetadataService =
            config.userProperties[Constants.INSTANCE_METADATA_SERVICE] as? StandardClusterInstanceMetadataService
        session.maxBinaryMessageBufferSize = Constants.MAX_FRAME_BYTES
        instanceMetadataService?.attach(session)
    }

    @OnMessage
    fun onMessage(session: Session, envelope: Envelope) {
        when (envelope.type) {
            INVOCATION -> doDispatch(session, envelope as InvocationEnvelope)
            METADATA_REQUEST -> instanceMetadataService?.pushTo(session)
            else -> {
                logger.error("Unsupported envelope type {}, closing session {}", envelope.type, session.id)
                session.close(CloseReason(CloseReason.CloseCodes.CANNOT_ACCEPT, "Unsupported envelope type ${envelope.type}"))
            }
        }
    }

    fun doDispatch(session: Session, envelope: InvocationEnvelope) {

        val handler = object : ResultAsyncHandler {

            override fun onInvocationResult(result: InvocationResult) {
                val mode = if (result.param() == InvocationResult.RETURN_VALUE) Mode.SYNC else Mode.ASYNC
                send(session, InvocationResultEnvelope(envelope.id, mode, result.param(), result))
            }

            override fun onInvocationError(error: InvocationError) {
                send(session, InvocationErrorEnvelope(envelope.id, error))
            }

        }

        dispatcher.dispatch(envelope.payload, handler)

    }

    private fun send(session: Session, envelope: Envelope) {
        try {
            session.asyncRemote.sendObject(envelope)
        } catch (ex: EncodeException) {
            logger.error("Failed to encode response envelope for session {}", session.id, ex)
            session.close(CloseReason(CloseReason.CloseCodes.UNEXPECTED_CONDITION, "Response encode failure."))
        } catch (ex: Exception) {
            logger.error("Failed to send response envelope for session {}", session.id, ex)
        }
    }

    @OnClose
    fun onClose(session: Session, closeReason: CloseReason) {
        instanceMetadataService?.detach(session)
    }

    @OnError
    fun onError(session: Session, throwable: Throwable) {
        logger.error("Endpoint error on session {}", session.id, throwable)
    }

}
