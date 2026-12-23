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

import java.util.Properties;
import java.util.function.Supplier;

/**
 * Installs the cluster fabric's server bindings (worker mode only): the invocation dispatcher,
 * the instance metadata service (with its runtime-event subscription), and the programmatic
 * {@link ServerEndpointConfig} that {@code ClusterServeModule} registers at bootstrap.
 *
 * <p>The {@link InstanceId} binding is owned by {@code ElementsCoreModule} in both modes (every
 * node is a cluster client and must carry a routing identity); this module consumes that binding
 * for the metadata service and endpoint config rather than re-binding it — Guice 7 treats a
 * private module re-binding a parent-bound key as a fatal error.</p>
 *
 * <h2>Configuration keys (prefix {@code dev.getelements.elements.cluster.})</h2>
 * <table>
 *     <caption>Cluster metadata configuration keys</caption>
 *     <tr><th>Key</th><th>Meaning</th><th>Default</th></tr>
 *     <tr><td>{@code metadata.near.capacity.quality}</td><td>quality (load/cores) at or above which the instance reports NEAR_CAPACITY</td><td>0.75</td></tr>
 *     <tr><td>{@code metadata.not.accepting.quality}</td><td>quality at or above which the instance reports NOT_ACCEPTING_JOBS</td><td>0.90</td></tr>
 *     <tr><td>{@code metadata.near.capacity.memory.percent}</td><td>heap use (percent) at or above which the instance reports NEAR_CAPACITY</td><td>85.0</td></tr>
 *     <tr><td>{@code metadata.not.accepting.memory.percent}</td><td>heap use (percent) at or above which the instance reports NOT_ACCEPTING_JOBS</td><td>95.0</td></tr>
 * </table>
 */
public class ClusterServerGuiceModule extends PrivateModule {

    public static final String CLUSTER_INSTANCE_ID = "dev.getelements.elements.cluster.instance.id";

    /** Quality (load/cores) at or above which the instance reports NEAR_CAPACITY. */
    public static final String METADATA_NEAR_CAPACITY_QUALITY =
            "dev.getelements.elements.cluster.metadata.near.capacity.quality";

    /** Quality (load/cores) at or above which the instance reports NOT_ACCEPTING_JOBS. */
    public static final String METADATA_NOT_ACCEPTING_QUALITY =
            "dev.getelements.elements.cluster.metadata.not.accepting.quality";

    /** Heap use (percent) at or above which the instance reports NEAR_CAPACITY. */
    public static final String METADATA_NEAR_CAPACITY_MEMORY_PERCENT =
            "dev.getelements.elements.cluster.metadata.near.capacity.memory.percent";

    /** Heap use (percent) at or above which the instance reports NOT_ACCEPTING_JOBS. */
    public static final String METADATA_NOT_ACCEPTING_MEMORY_PERCENT =
            "dev.getelements.elements.cluster.metadata.not.accepting.memory.percent";

    private final com.google.inject.Provider<Properties> configurationSupplier;

    public ClusterServerGuiceModule(final com.google.inject.Provider<Properties> configurationSupplier) {
        this.configurationSupplier = configurationSupplier;
    }

    @Override
    protected void configure() {

        bind(RemoteInvocationDispatcher.class).to(StandardRemoteInvocationDispatcher.class).asEagerSingleton();

        expose(RemoteInvocationDispatcher.class);
        expose(ServerEndpointConfig.class);
        expose(StandardClusterInstanceMetadataService.class);

    }

    /**
     * Builds the invocation dispatcher and explicitly subscribes it to the root registry's
     * {@code RUNTIME_LOADED}/{@code RUNTIME_UNLOADED} events — the Phase-2 wiring decision. The
     * dispatcher is a plain Guice singleton, so its {@code @ElementEventConsumer} methods are
     * never scanned (verified empirically against {@code DefaultElementLoaderFactory}: annotation
     * consumption only reaches exported element services); without this subscription the worker
     * never learns about loaded deployments and every remote invocation fails with
     * "No runtime loaded for deployment".
     *
     * <p>The subscription is deliberately never unsubscribed: the dispatcher and the root registry
     * are process-lifetime singletons in worker mode.</p>
     */
    @Provides
    @Singleton
    StandardRemoteInvocationDispatcher provideRemoteInvocationDispatcher(
            @com.google.inject.name.Named(dev.getelements.elements.sdk.ElementRegistry.ROOT)
            final ElementRegistry elementRegistry) {

        final var dispatcher = new StandardRemoteInvocationDispatcher();

        elementRegistry.onEvent(event -> {

            if (ElementRuntimeService.RUNTIME_LOADED.equals(event.getEventName())) {
                event.getEventArguments().stream()
                        .filter(ElementRuntimeService.RuntimeRecord.class::isInstance)
                        .map(ElementRuntimeService.RuntimeRecord.class::cast)
                        .findFirst()
                        .ifPresent(dispatcher::onRuntimeLoaded);
            } else if (ElementRuntimeService.RUNTIME_UNLOADED.equals(event.getEventName())) {
                event.getEventArguments().stream()
                        .filter(String.class::isInstance)
                        .map(String.class::cast)
                        .findFirst()
                        .ifPresent(dispatcher::onRuntimeUnloaded);
            }

        });

        return dispatcher;

    }

    @Provides
    StandardClusterInstanceMetadataService provideInstanceMetadataService(
            final InstanceId instanceId,
            @com.google.inject.name.Named(dev.getelements.elements.sdk.ElementRegistry.ROOT)
            final ElementRegistry elementRegistry) {

        // Read straight from the configuration supplier (see ClusterClientGuiceModule's note:
        // ConfigurationModule binds every property key generically, and a private module
        // re-binding a key is fatal under Guice 7).
        final var properties = configurationSupplier.get();

        return new StandardClusterInstanceMetadataService(
                instanceId,
                elementRegistry,
                doubleValue(properties, METADATA_NEAR_CAPACITY_QUALITY, 0.75),
                doubleValue(properties, METADATA_NOT_ACCEPTING_QUALITY, 0.90),
                doubleValue(properties, METADATA_NEAR_CAPACITY_MEMORY_PERCENT, 85.0),
                doubleValue(properties, METADATA_NOT_ACCEPTING_MEMORY_PERCENT, 95.0));

    }

    private static double doubleValue(final Properties properties, final String key, final double fallback) {
        final var raw = properties.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        return Double.parseDouble(raw.trim());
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
