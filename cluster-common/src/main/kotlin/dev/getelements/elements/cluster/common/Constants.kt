package dev.getelements.elements.cluster.common

/**
 * Shared constants for the cluster wire protocol, used by both [BinaryPayloadWriterEncoder] and
 * [BinaryPayloadReaderDecoder] so the two stay in sync on frame layout.
 */
object Constants {

    /**
     * Prefix for all cluster-fabric configuration keys.
     */
    const val CONFIG_PREFIX = "dev.getelements.elements.cluster."


    /**
     * Magic number written at the start of every encoded [dev.getelements.elements.cluster.common.dto.Envelope]
     * frame by [BinaryPayloadWriterEncoder] and verified by [BinaryPayloadReaderDecoder] before decoding,
     * to catch malformed or incompatible frames early.
     */
    const val ENCODER_MAGIC_HEADER = 0x00010000

    /**
     * The wire-visible path served by the fabric's invocation endpoint. Resolved 2026-11-30 per
     * the design review: `/cluster/v1`, not the WIP's `/remote`.
     */
    const val ENDPOINT_PATH = "/cluster/v1"

    /**
     * Default HTTP client timeout (msec) used by the cluster fabric's peer connections.
     */
    const val HTTP_TIMEOUT_MSEC = "dev.getelements.elements.cluster.http.timeout.msec"

    /**
     * DNS SRV query template used by SRV-based [dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService]
     * implementations to discover cluster instances.
     */
    const val SRV_QUERY = "dev.getelements.elements.cluster.srv.query"

    /**
     * Optional comma-separated list of DNS servers to consult for [SRV_QUERY] lookups, bypassing the
     * system resolver. Empty means use the system default.
     */
    const val SRV_SERVERS = "dev.getelements.elements.cluster.srv.servers"

}