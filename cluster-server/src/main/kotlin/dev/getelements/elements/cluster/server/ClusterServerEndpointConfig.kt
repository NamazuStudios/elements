package dev.getelements.elements.cluster.server

import dev.getelements.elements.cluster.common.BinaryPayloadReaderDecoder
import dev.getelements.elements.cluster.common.BinaryPayloadWriterEncoder
import dev.getelements.elements.cluster.server.Constants.INVOCATION_DISPATCHER
import dev.getelements.elements.sdk.cluster.remote.RemoteInvocationDispatcher
import dev.getelements.elements.sdk.util.io.PayloadReader
import dev.getelements.elements.sdk.util.io.PayloadWriter
import jakarta.websocket.Decoder
import jakarta.websocket.Encoder
import jakarta.websocket.EndpointConfig
import jakarta.websocket.HandshakeResponse
import jakarta.websocket.server.HandshakeRequest
import jakarta.websocket.server.ServerEndpointConfig

/**
 * Programmatic [ServerEndpointConfig] for [JakartaWebsocketInvocationEndpoint]: declares the codec
 * pair and injects the [RemoteInvocationDispatcher] plus the {@code PayloadWriter}/{@code
 * PayloadReader} into the config's user properties, where {@code @OnOpen} and the codecs' {@code
 * init(EndpointConfig)} find them. A bare annotation-scanned endpoint cannot inject these — which
 * is why registration at bootstrap uses this config, not the annotation alone.
 */
class ClusterServerEndpointConfig @JvmOverloads constructor(
    dispatcher: RemoteInvocationDispatcher,
    payloadWriter: PayloadWriter,
    payloadReader: PayloadReader,
    instanceMetadataService: StandardClusterInstanceMetadataService? = null
) : ServerEndpointConfig by ServerEndpointConfig.Builder.create(
    JakartaWebsocketInvocationEndpoint::class.java,
    Constants.ENDPOINT_PATH
)
    .encoders(listOf<Class<out Encoder>>(BinaryPayloadWriterEncoder::class.java))
    .decoders(listOf<Class<out Decoder>>(BinaryPayloadReaderDecoder::class.java))
    .build() {

    private val properties = HashMap<String, Any>(
        buildMap {
            put(INVOCATION_DISPATCHER, dispatcher)
            put(BinaryPayloadWriterEncoder.PAYLOAD_WRITER, payloadWriter)
            put(BinaryPayloadReaderDecoder.PAYLOAD_READER, payloadReader)
            if (instanceMetadataService != null) {
                put(Constants.INSTANCE_METADATA_SERVICE, instanceMetadataService)
            }
        }
    )

    override fun getUserProperties(): MutableMap<String, Any> = properties

}
