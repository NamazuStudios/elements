package dev.getelements.elements.cluster.server

object Constants {

    /**
     * The wire-visible path served by [JakartaWebsocketInvocationEndpoint] — defined in
     * [dev.getelements.elements.cluster.common.Constants.ENDPOINT_PATH] (shared with the client's
     * discovery address construction).
     */
    const val ENDPOINT_PATH = dev.getelements.elements.cluster.common.Constants.ENDPOINT_PATH

    /**
     * Per-frame size cap (bytes) applied to each session, matching the plan's 10 MiB limit.
     * Delegates to the shared wire constant so both ends cannot drift.
     */
    const val MAX_FRAME_BYTES = dev.getelements.elements.cluster.common.Constants.MAX_FRAME_BYTES

    @JvmField
    val INVOCATION_DISPATCHER = "dev.getelements.elements.cluster.server.invocation.dispatcher"

    @JvmField
    val INSTANCE_METADATA_SERVICE = "dev.getelements.elements.cluster.server.instance.metadata.service"

}
