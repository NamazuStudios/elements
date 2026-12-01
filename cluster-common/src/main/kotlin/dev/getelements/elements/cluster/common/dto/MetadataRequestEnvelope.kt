package dev.getelements.elements.cluster.common.dto

/**
 * Requests the server's current [dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata].
 * Sent by a client immediately after the handshake completes, closing the attach race where the
 * server's session-open push can arrive before the client's demultiplexer is installed. The server
 * answers with an [InstanceMetadataEnvelope].
 */
class MetadataRequestEnvelope : Envelope {

    override val type: Envelope.Type = Envelope.Type.METADATA_REQUEST

    override val payload: Any = Unit

}
