package dev.getelements.elements.cluster.server.guice;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import dev.getelements.elements.cluster.common.Constants;
import dev.getelements.elements.cluster.server.StandardClusterInstanceMetadataService;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvocationDispatcher;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import jakarta.websocket.server.ServerEndpointConfig;
import org.testng.annotations.Test;

import java.util.function.Consumer;

import static com.google.inject.name.Names.named;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;

/**
 * Regression coverage for the CI failure where this module bound {@link InstanceId} itself:
 * {@code ElementsWebServices} injects an {@code InstanceId} in both launch modes, but only
 * worker-mode graphs installed this module — external-mode graphs had no binding at all. Now
 * {@code ElementsCoreModule} owns the binding unconditionally and this module consumes it (Guice
 * 7 treats a private module re-binding a parent-bound key as a fatal error, so the module must
 * not bind it again).
 */
public class ClusterServerGuiceModuleWiringTest {

    private static class StubRegistry implements ElementRegistry {

        @Override
        public java.util.stream.Stream<Element> stream() {
            return java.util.stream.Stream.empty();
        }

        @Override
        public dev.getelements.elements.sdk.MutableElementRegistry newSubordinateRegistry() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void publish(final Event event) {}

        @Override
        public Subscription onEvent(final Consumer<Event> onEvent) {
            return () -> {};
        }

        @Override
        public Subscription onClose(final Consumer<ElementRegistry> onClose) {
            return () -> {};
        }

        @Override
        public void close() {}

    }

    @Test
    public void consumesParentInstanceIdBinding() {

        final var injector = Guice.createInjector(
                new AbstractModule() {
                    @Override
                    protected void configure() {
                        bind(InstanceId.class).toInstance(InstanceId.randomInstanceId());
                        bind(ElementRegistry.class)
                                .annotatedWith(named(ElementRegistry.ROOT))
                                .toInstance(new StubRegistry());
                        bind(PayloadReader.class).toInstance(new PayloadReader() {
                            @Override
                            public <T> T convert(final Class<T> to, final Object from) { return null; }
                            @Override
                            public <T> T read(final Class<T> payloadType, final java.io.InputStream stream) { return null; }
                        });
                        bind(PayloadWriter.class).toInstance((payload, stream) -> {});
                    }
                },
                new ClusterServerGuiceModule(() -> new java.util.Properties()));

        assertNotNull(injector.getInstance(RemoteInvocationDispatcher.class));
        assertNotNull(injector.getInstance(StandardClusterInstanceMetadataService.class));

        final var endpointConfig = injector.getInstance(ServerEndpointConfig.class);
        assertEquals(endpointConfig.getPath(), Constants.ENDPOINT_PATH,
                "The endpoint config must serve the wire-visible /cluster/v1 path.");

    }

}
