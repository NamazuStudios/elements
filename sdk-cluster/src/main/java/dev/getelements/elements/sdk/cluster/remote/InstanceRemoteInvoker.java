package dev.getelements.elements.sdk.cluster.remote;

import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * An extension of {@link RemoteInvoker} which is tied to a specific instance. This remote invoker carries with it
 */
public interface InstanceRemoteInvoker extends RemoteInvoker {

    /**
     * Gets the last known {@link InstanceMetadata}.
     *
     * @return the instance metadata
     */
    InstanceMetadata getInstanceMetadata();

    /**
     * Called when the {@link InstanceRemoteInvoker} receives an update from the remote.
     *
     * @param onMetadata called when new metadata is availble
     * @return a subscription
     */
    Subscription onMetadataUpdate(Consumer<InstanceMetadata> onMetadata);

    /**
     * Called when the {@link InstanceRemoteInvoker} receives an update from the remote.
     *
     * @param onMetadata called when new metadata is availble
     * @return a subscription
     */
    Subscription onMetadataUpdate(BiConsumer<Subscription, InstanceMetadata> onMetadata);

    /**
     * Asks the remote instance to re-send its current {@link InstanceMetadata}.
     *
     * <p>This closes the session-attach race: the server pushes metadata on session open and the
     * client requests it right after — but the push can arrive before the client's message handler
     * is installed, and the request can arrive before the server's session-open handlers are
     * active, so either side can silently drop its half. A registry that attaches a peer with no
     * usable metadata (see {@code StandardRemoteInvokerRegistry}) calls this to force a fresh
     * answer, which is guaranteed to be delivered over the now-fully-open session.</p>
     */
    void requestInstanceMetadata();

}
