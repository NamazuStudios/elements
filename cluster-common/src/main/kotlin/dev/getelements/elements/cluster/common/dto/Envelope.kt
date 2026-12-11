package dev.getelements.elements.cluster.common.dto

/**
 * The wire-level message wrapping a single cluster protocol payload sent or received over the
 * WebSocket transport. Every message exchanged between cluster peers is framed as an [Envelope]:
 * [type] identifies which concrete subtype ([InvocationEnvelope], [InvocationResultEnvelope],
 * [InvocationErrorEnvelope], or [InstanceMetadataEnvelope]) the message is, which
 * [BinaryPayloadWriterEncoder]/[BinaryPayloadReaderDecoder] use as a discriminator to encode/decode
 * the appropriate [payload] without relying on reflection.
 *
 * Deliberately non-generic: Jakarta WebSocket containers resolve a binary decoder's object type by
 * inspecting the `Decoder.Binary<T>` type argument and require it to be a raw class — a generic
 * type argument (e.g. `Envelope<Any>`) fails container registration. Each concrete subtype carries
 * its own typed [payload]; consumers narrow by [type] and cast.
 */
sealed interface Envelope {

    /**
     * The discriminator identifying the concrete [Envelope] subtype, and by extension the wire
     * format of [payload]. Used by [BinaryPayloadWriterEncoder] and [BinaryPayloadReaderDecoder]
     * to encode/decode the correct concrete type.
     */
    val type: Type

    /**
     * The actual protocol payload carried by this envelope, typed by the concrete subtype.
     */
    val payload: Any

    /**
     * Enumerates the kinds of [Envelope] that can appear on the wire.
     */
    enum class Type {

        /**
         * Indicates a null envelope; no payload is present.
         */
        NULL,

        /**
         * Indicates an [InvocationEnvelope] carrying a remote method invocation request.
         */
        INVOCATION,

        /**
         * Indicates an [InvocationResultEnvelope] carrying the successful result of a remote invocation.
         */
        INVOCATION_RESULT,

        /**
         * Indicates an [InvocationErrorEnvelope] carrying the failure of a remote invocation.
         */
        INVOCATION_ERROR,

        /**
         * Indicates an [InstanceMetadataEnvelope] carrying metadata describing a cluster instance.
         */
        INSTANCE_METADATA,

        /**
         * Requests an [InstanceMetadataEnvelope] with the server's current metadata. Sent by the
         * client after the handshake; carries no payload. Appended 2026-12-01 (append-only rule).
         */
        METADATA_REQUEST

    }

}
