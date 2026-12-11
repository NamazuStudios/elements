package dev.getelements.elements.cluster.server;

import dev.getelements.elements.cluster.client.JakartaWebsocketRemoteInvoker;
import dev.getelements.elements.cluster.client.StandardRemoteInvokerRegistry;
import dev.getelements.elements.cluster.client.StaticInstanceDiscoveryService;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadReader;
import dev.getelements.elements.cluster.common.kryo.KryoPayloadWriter;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.ElementScope;
import dev.getelements.elements.sdk.ElementType;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.ServiceLocator;
import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.address.ElementAddress;
import dev.getelements.elements.sdk.cluster.address.RemoteInstanceSelector;
import dev.getelements.elements.sdk.cluster.id.DeploymentId;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import dev.getelements.elements.sdk.cluster.remote.annotation.Dispatch;
import dev.getelements.elements.sdk.cluster.remote.annotation.Serialize;
import dev.getelements.elements.sdk.cluster.remote.dto.Invocation;
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata;
import dev.getelements.elements.sdk.cluster.remote.exception.RoutingException;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.model.system.ElementDeployment;
import dev.getelements.elements.sdk.model.system.ElementDeploymentState;
import dev.getelements.elements.sdk.record.ElementDefinitionRecord;
import dev.getelements.elements.sdk.record.ElementRecord;
import dev.getelements.elements.sdk.record.ElementServiceKey;
import dev.getelements.elements.sdk.util.io.PayloadReader;
import dev.getelements.elements.sdk.util.io.PayloadWriter;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import jakarta.websocket.server.ServerContainer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static java.lang.String.format;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * Phase 2's acceptance gate: two full cluster nodes in one JVM — each a Jetty server hosting the
 * invocation endpoint with its own dispatcher and metadata service — connected through a
 * {@code StandardRemoteInvokerRegistry} fed by a {@code StaticInstanceDiscoveryService}. The test
 * routes invocations to both nodes through the registry, verifying deployment-based selector
 * matching, metadata-driven routing, and that each node publishes its
 * {@code INSTANCE_METADATA} on session attach.
 */
public class ClusterTwoNodeRoundTripTest {

    private static final String ELEMENT_NAME = "two-node-element";

    private final PayloadWriter payloadWriter = new KryoPayloadWriter();

    private final PayloadReader payloadReader = new KryoPayloadReader();

    private Server serverA;

    private Server serverB;

    private int portA;

    private int portB;

    private StandardRemoteInvocationDispatcher dispatcherA;

    private StandardRemoteInvocationDispatcher dispatcherB;

    private StandardClusterInstanceMetadataService metadataA;

    private StandardClusterInstanceMetadataService metadataB;

    private StaticInstanceDiscoveryService discoveryService;

    private StandardRemoteInvokerRegistry registry;

    @BeforeClass
    public void startCluster() throws Exception {

        serverA = startNode("deployment-node-a", new TestServiceImplA(), id -> metadataA = id);
        portA = serverA.getConnectors()[0] instanceof ServerConnector sc ? sc.getLocalPort() : -1;

        serverB = startNode("deployment-node-b", new TestServiceImplB(), id -> metadataB = id);
        portB = serverB.getConnectors()[0] instanceof ServerConnector sc ? sc.getLocalPort() : -1;

        discoveryService = new StaticInstanceDiscoveryService(List.of(
                format("ws://localhost:%d%s", portA, Constants.ENDPOINT_PATH),
                format("ws://localhost:%d%s", portB, Constants.ENDPOINT_PATH)));

        registry = new StandardRemoteInvokerRegistry(
                discoveryService,
                hostInfo -> {
                    final var invoker = new JakartaWebsocketRemoteInvoker();
                    invoker.connect(hostInfo.address(), payloadWriter, payloadReader, 10, TimeUnit.SECONDS);
                    return invoker;
                });

        discoveryService.start();
        registry.rediscover();
        registry.dialAll();

        // Wait for both peers to become READY.
        final var deadline = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < deadline
                && (registry.countInState(StandardRemoteInvokerRegistry.PeerState.READY) < 2)) {
            Thread.sleep(100);
        }

        assertEquals(registry.countInState(StandardRemoteInvokerRegistry.PeerState.READY), 2,
                "Both peers must reach READY");

    }

    @AfterClass(alwaysRun = true)
    public void stopCluster() throws Exception {
        if (registry != null) registry.close();
        if (discoveryService != null) discoveryService.close();
        if (serverA != null) serverA.stop();
        if (serverB != null) serverB.stop();
    }

    private Server startNode(
            final String deploymentName,
            final Object serviceInstance,
            final Consumer<StandardClusterInstanceMetadataService> metadataSink) throws Exception {

        final var server = new Server();
        final var connector = new ServerConnector(server);
        server.addConnector(connector);

        final var context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.setContextPath("/");

        JakartaWebSocketServletContainerInitializer.configure(context, (servletContext, container) -> {

            final var dispatcher = new StandardRemoteInvocationDispatcher();
            final var instanceId = InstanceId.randomInstanceId();
            final var registry = new MutableRegistrySpy();
            final var metadataService = new StandardClusterInstanceMetadataService(
                    instanceId, registry, 2.0, 3.0, 200.0, 300.0);

            final var deployment = new ElementDeployment(
                    deploymentName, deploymentName, null, null, Map.of(), Map.of(), Map.of(),
                    List.of(), List.of(), false, false, List.of(),
                    ElementDeploymentState.UNLOADED, 0L);

            final var runtimeRecord = new ElementRuntimeService.RuntimeRecord(
                    deployment,
                    ElementRuntimeService.RuntimeStatus.CLEAN,
                    false,
                    null,
                    List.of(newElement(ELEMENT_NAME, TestService.class, serviceInstance)),
                    List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of(),
                    List.of(), List.of(), List.of());

            // Explicit event subscription — the verified Phase-2 wiring for the dispatcher's
            // runtime tracking.
            final var subscription = registry.onEvent(event -> {
                if (ElementRuntimeService.RUNTIME_LOADED.equals(event.getEventName())) {
                    final var record = event.getEventArguments().stream()
                            .filter(ElementRuntimeService.RuntimeRecord.class::isInstance)
                            .map(ElementRuntimeService.RuntimeRecord.class::cast)
                            .findFirst().orElse(null);
                    if (record != null) dispatcher.onRuntimeLoaded(record);
                }
            });

            registry.publish(runtimeLoadedEvent(runtimeRecord));
            subscription.unsubscribe();

            final var endpointConfig = new ClusterServerEndpointConfig(
                    dispatcher, payloadWriter, payloadReader, metadataService);

            ((ServerContainer) container).addEndpoint(endpointConfig);

            metadataSink.accept(metadataService);

        });

        server.setHandler(context);
        server.start();
        return server;

    }

    private Event runtimeLoadedEvent(final ElementRuntimeService.RuntimeRecord record) {
        return new Event() {
            @Override
            public String getEventName() {
                return ElementRuntimeService.RUNTIME_LOADED;
            }

            @Override
            public List<Object> getEventArguments() {
                return List.of(record);
            }
        };
    }

    @Test
    public void routesToDeploymentA() throws Exception {

        final var selector = deploymentSelector("deployment-node-a");

        final var result = registry.getBestRemoteInvoker(selector).invokeSync(
                newInvocation(selector, "echo", List.of("hello")),
                List.of(),
                error -> {});

        assertEquals(result, "A:hello");

    }

    @Test
    public void routesToDeploymentB() throws Exception {

        final var selector = deploymentSelector("deployment-node-b");

        final var result = registry.getBestRemoteInvoker(selector).invokeSync(
                newInvocation(selector, "echo", List.of("hello")),
                List.of(),
                error -> {});

        assertEquals(result, "B:hello");

    }

    @Test
    public void metadataIsPublishedByBothNodes() {

        // Each peer session should have pushed INSTANCE_METADATA on attach — verify via the
        // invokers' tracked metadata (through a direct peek at the registry snapshot).
        final var all = registry.getAllInstanceMetadata();

        assertEquals(all.size(), 2, "Both nodes tracked");
        assertTrue(all.stream().allMatch(m -> m.instanceId() != null
                        && !m.instanceId().equals(InstanceId.NULL_INSTANCE_ID)),
                "Each node reported its instance id: " + all);

    }

    @Test
    public void unknownDeploymentFailsRouting() {

        final var selector = deploymentSelector("deployment-no-such");

        var routed = false;
        try {
            registry.getBestRemoteInvoker(selector).invokeSync(
                    newInvocation(selector, "echo", List.of("x")), List.of(), error -> {});
            routed = true;
        } catch (final RoutingException expected) {
            // No peer hosts this deployment — routing fails fast per the no-buffering rule.
        } catch (final Exception unexpected) {
            throw new AssertionError("Expected a RoutingException, got: " + unexpected, unexpected);
        }

        assertTrue(!routed, "Must not route to a deployment no peer hosts");

    }

    private RemoteInstanceSelector deploymentSelector(final String deploymentName) {
        return new RemoteInstanceSelector(null, DeploymentId.forUniqueName(deploymentName));
    }

    private Invocation newInvocation(
            final RemoteInstanceSelector selector,
            final String methodName,
            final List<Object> arguments) {

        final var elementAddress = selector.withElement(ELEMENT_NAME, ElementAddress.DEFAULT_INDEX);
        final var serviceAddress = elementAddress.withService(TestService.class.getName());
        final var methodAddress = serviceAddress.withMethod("echo", List.of("java.lang.String"));

        return new Invocation(methodAddress, List.of("java.lang.String"), arguments, Dispatch.Type.SYNCHRONOUS);

    }

    private static Element newElement(
            final String elementName,
            final Class<?> serviceInterface,
            final Object serviceInstance) {

        final var definition = new ElementDefinitionRecord(
                ClusterTwoNodeRoundTripTest.class.getPackage(),
                elementName,
                false,
                List.of(),
                null);

        final var elementRecord = new ElementRecord(
                ElementType.SHARED_CLASSPATH,
                definition,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                ClusterTwoNodeRoundTripTest.class.getClassLoader());

        final ServiceLocator serviceLocator = new ServiceLocator() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> Optional<Supplier<T>> findInstance(final ElementServiceKey<T> key) {
                if (serviceInterface.equals(key.type())) {
                    final Supplier<T> supplier = () -> (T) serviceInstance;
                    return Optional.of(supplier);
                }
                return Optional.empty();
            }
        };

        return new Element() {

            @Override
            public ElementRecord getElementRecord() {
                return elementRecord;
            }

            @Override
            public ServiceLocator getServiceLocator() {
                return serviceLocator;
            }

            @Override
            public ElementRegistry getElementRegistry() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ElementScope.Builder withScope() {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<ElementScope> findCurrentScope() {
                return Optional.empty();
            }

            @Override
            public void publish(final Event event) {
            }

            @Override
            public Subscription onClose(final Consumer<Element> onClose) {
                return () -> {};
            }

            @Override
            public void close() {
            }

        };

    }

    /**
     * Minimal ElementRegistry exposing publish/onEvent for the explicit runtime-event subscription.
     */
    private static class MutableRegistrySpy implements ElementRegistry {

        private final List<Consumer<Event>> consumers = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void publish(final Event event) {
            consumers.forEach(c -> c.accept(event));
        }

        @Override
        public Subscription onEvent(final Consumer<Event> onEvent) {
            consumers.add(onEvent);
            return () -> consumers.remove(onEvent);
        }

        @Override
        public void close() {
            consumers.clear();
        }

        @Override
        public Subscription onClose(final Consumer<ElementRegistry> onClose) {
            return () -> {};
        }

        @Override
        public java.util.stream.Stream<Element> stream() {
            return java.util.stream.Stream.empty();
        }

        @Override
        public dev.getelements.elements.sdk.MutableElementRegistry newSubordinateRegistry() {
            throw new UnsupportedOperationException();
        }

    }

    private interface TestService {

        String echo(@Serialize String value);

    }

    private static class TestServiceImplA implements TestService {
        @Override
        public String echo(final String value) {
            return "A:" + value;
        }
    }

    private static class TestServiceImplB implements TestService {
        @Override
        public String echo(final String value) {
            return "B:" + value;
        }
    }

}
