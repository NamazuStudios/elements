package dev.getelements.elements.cluster.server

object Constants {

    /**
     * The wire-visible path served by [JakartaWebsocketInvocationEndpoint]. Resolved 2026-11-30
     * per the design review: `/cluster/v1`, not the WIP's `/remote`.
     */
    const val ENDPOINT_PATH = "/cluster/v1"

    /**
     * Per-frame size cap (bytes) applied to each session, matching the plan's 10 MiB limit.
     */
    const val MAX_FRAME_BYTES = 10 * 1024 * 1024

    @JvmField
    val INVOCATION_DISPATCHER = "dev.getelements.elements.cluster.server.invocation.dispatcher"

    @JvmField
    val INSTANCE_METADATA_SERVICE = "dev.getelements.elements.cluster.server.instance.metadata.service"

}
