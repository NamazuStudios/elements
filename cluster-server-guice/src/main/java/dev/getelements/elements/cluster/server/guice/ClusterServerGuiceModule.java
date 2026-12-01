package dev.getelements.elements.cluster.server.guice;

import com.google.inject.PrivateModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import dev.getelements.elements.cluster.server.ClusterServerEndpointConfig;
import dev.getelements.elements.cluster.server.StandardClusterInstanceMetadataService;
import dev.getelements.elements.cluster.server.StandardRemoteInvocationDispatcher;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvocationDispatcher;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import jakarta.inject.Named;
import jakarta.websocket.server.ServerEndpointConfig;

/**
 * Installs the cluster fabric's server bindings (worker mode only): the invocation dispatcher,
 * the instance metadata service (with its runtime-event subscription), and the programmatic
 * {@link ServerEndpointConfig} that {@code deployment-jetty}'s cluster serve module registers at
 * bootstrap.
 *
 * <p>The {@link InstanceId} binding names this node in the cluster; the default assigns a fresh
 * random id per process, matching the historical {@code RandomInstanceIdModule} behavior.</p>
 */
public class ClusterServerGuiceModule extends PrivateModule {

    public static final String CLUSTER_INSTANCE_ID = "dev.getelements.elements.cluster.instance.id";

    private final com.google.inject.Provider<InstanceId> instanceIdProvider;

    public ClusterServerGuiceModule(final com.google.inject.Provider<InstanceId> instanceIdProvider) {
        this.instanceIdProvider = instanceIdProvider;
    }

    @Override
    protected void configure() {

        bind(RemoteInvocationDispatcher.class).to(StandardRemoteInvocationDispatcher.class).asEagerSingleton();
        bind(InstanceId.class).toInstance(instanceIdProvider.get());

        expose(RemoteInvocationDispatcher.class);
        expose(InstanceId.class);
        expose(ServerEndpointConfig.class);
        expose(StandardClusterInstanceMetadataService.class);

    }

    @Provides
    StandardClusterInstanceMetadataService provideInstanceMetadataService(
            final InstanceId instanceId,
            @com.google.inject.name.Named(dev.getelements.elements.sdk.ElementRegistry.ROOT)
            final ElementRegistry elementRegistry) {
        return new StandardClusterInstanceMetadataService(instanceId, elementRegistry);
    }

    @Provides
    ServerEndpointConfig provideServerEndpointConfig(
            final RemoteInvocationDispatcher dispatcher,
            final PayloadWriter payloadWriter,
            final PayloadReader payloadReader,
            final StandardClusterInstanceMetadataService instanceMetadataService) {
        return new ClusterServerEndpointConfig(dispatcher, payloadWriter, payloadReader, instanceMetadataService);
    }

}
