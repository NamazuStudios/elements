package dev.getelements.elements.cluster.client;

import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.cluster.address.RemoteElementAddress;
import dev.getelements.elements.sdk.cluster.address.RemoteInstanceSelector;
import dev.getelements.elements.sdk.cluster.id.DeploymentId;
import dev.getelements.elements.sdk.cluster.remote.AsyncOperation;
import dev.getelements.elements.sdk.cluster.remote.RemoteElement;
import dev.getelements.elements.sdk.cluster.remote.RemoteElementRegistry;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvoker;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry;
import dev.getelements.elements.sdk.cluster.remote.annotation.Dispatch;
import dev.getelements.elements.sdk.cluster.remote.annotation.RemotelyInvokable;
import dev.getelements.elements.sdk.cluster.remote.annotation.Serialize;
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata;
import dev.getelements.elements.sdk.cluster.remote.dto.Invocation;
import dev.getelements.elements.sdk.cluster.remote.dto.InvocationResult;
import dev.getelements.elements.sdk.cluster.remote.exception.RoutingException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Unit-level verification of {@link StandardRemoteElementRegistry}: with a stub
 * {@link RemoteInvokerRegistry} handing back a scripted {@link RemoteInvoker}, the registry must
 * resolve the connected invoker for the selector, return a remote element, and build a proxy whose
 * {@code @RemotelyInvokable} methods dispatch to the invoker carrying the correct
 * {@code RemoteElementAddress} — the element address, the service (named and unnamed), and the
 * method. A selector with no peer yields an empty lookup, per the registry contract.
 */
public class StandardRemoteElementRegistryTest {

    private static final String ELEMENT_NAME = "unit-element";

    private static final DeploymentId DEPLOYMENT_ID = DeploymentId.forUniqueName("unit-deployment");

    private RemoteInvokerRegistry stubRemoteInvokerRegistry;

    private StubRemoteInvoker invoker;

    private RemoteElementRegistry registry;

    /**
     * Minimal {@link RemoteInvokerRegistry} handing back one scripted invoker.
     */
    private static class StubRemoteInvokerRegistry implements RemoteInvokerRegistry {

        private final StubRemoteInvoker invoker;

        StubRemoteInvokerRegistry(final StubRemoteInvoker invoker) {
            this.invoker = invoker;
        }

        @Override public List<InstanceMetadata> getAllInstanceMetadata() { return List.of(); }

        @Override public dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker getBestRemoteInvoker(
                final RemoteInstanceSelector remoteInstanceSelector) {
            return invoker;
        }

        @Override public List<dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker> getAllRemoteInvokers(
                final RemoteInstanceSelector remoteInstanceSelector) {
            return List.of(invoker);
        }

    }

    @BeforeClass
    public void setUp() {
        invoker = new StubRemoteInvoker();
        stubRemoteInvokerRegistry = new StubRemoteInvokerRegistry(invoker);
        registry = new StandardRemoteElementRegistry(stubRemoteInvokerRegistry);
    }

    @Test
    public void resolvesElementAndBuildsDispatchingProxy() throws Exception {

        final var address = new RemoteElementAddress(
                new RemoteInstanceSelector(null, DEPLOYMENT_ID),
                new dev.getelements.elements.sdk.address.ElementAddress(ELEMENT_NAME));

        final Optional<RemoteElement> lookedUp = registry.find(address);
        assertTrue(lookedUp.isPresent(), "The stub registry connects the selector, so the lookup must succeed.");

        final var remoteElement = lookedUp.orElseThrow();
        assertNotNull(remoteElement);

        final var proxy = remoteElement
                .getProxy(EchoService.class)
                .withDefaultHashCodeAndEquals()
                .withToString("EchoService@unit")
                .build();

        // The proxy dispatches synchronously through the invoker with the wire result.
        invoker.nextResult = "unit-echo:hello";
        assertEquals(proxy.echo("hello"), "unit-echo:hello");

        // The captured invocation must carry the full address chain: element -> service -> method.
        final var sent = invoker.lastInvocation;
        assertEquals(sent.address().service().element().address().name(), ELEMENT_NAME);
        assertEquals(sent.address().service().service().type(), EchoService.class.getName());
        assertEquals(sent.address().method().name(), "echo");
        assertEquals(sent.parameters(), List.of("java.lang.String"));
        assertEquals(sent.arguments(), List.of("hello"));
        assertEquals(sent.dispatchType(), Dispatch.Type.SYNCHRONOUS);

        // The element's record now reflects the proxied service's remotely-invokable surface.
        final var record = remoteElement.getElementRecord();
        assertEquals(record.address(), address);
        assertEquals(record.services().size(), 1);
        assertEquals(record.services().getFirst().address().service().type(), EchoService.class.getName());
        assertEquals(record.services().getFirst().methods().size(), 1);
        assertEquals(record.services().getFirst().methods().getFirst().address().method().name(), "echo");

    }

    @Test
    public void namedServiceKeyIsAddressed() {

        final var address = new RemoteElementAddress(
                new RemoteInstanceSelector(null, DEPLOYMENT_ID),
                new dev.getelements.elements.sdk.address.ElementAddress(ELEMENT_NAME));

        final var remoteElement = registry.find(address).orElseThrow();

        final var namedProxy = remoteElement
                .getProxy(new dev.getelements.elements.sdk.record.ElementServiceKey<>(EchoService.class, "secondary"))
                .build();

        invoker.nextResult = "named";
        assertEquals(namedProxy.echo("x"), "named");

        final var sent = invoker.lastInvocation;
        assertEquals(sent.address().service().service().name(), "secondary",
                "A named service key must address the named service.");

    }

    @Test
    public void unroutableSelectorYieldsEmptyLookup() {

        final var registryWithNoPeers = new StandardRemoteElementRegistry(new RemoteInvokerRegistry() {
            @Override public List<InstanceMetadata> getAllInstanceMetadata() { return List.of(); }
            @Override public dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker getBestRemoteInvoker(
                    final RemoteInstanceSelector remoteInstanceSelector) {
                throw new RoutingException("No peer hosts the selector.");
            }
            @Override public List<dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker> getAllRemoteInvokers(
                    final RemoteInstanceSelector remoteInstanceSelector) { return List.of(); }
        });

        final var address = new RemoteElementAddress(
                new RemoteInstanceSelector(null, DEPLOYMENT_ID),
                new dev.getelements.elements.sdk.address.ElementAddress(ELEMENT_NAME));

        assertFalse(registryWithNoPeers.find(address).isPresent(),
                "An unroutable selector must yield an empty lookup, not an exception.");

    }

    /**
     * The proxy surface: a single synchronously-dispatched, remotely-invokable echo method.
     */
    public interface EchoService {

        @RemotelyInvokable
        String echo(@Serialize String value);

    }

    /**
     * Records the last invocation and answers with a scripted result.
     */
    private static class StubRemoteInvoker implements dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker {

        volatile Object nextResult;

        volatile Invocation lastInvocation;

        @Override
        public CompletionStage<Object> invokeCompletionStage(
                final Invocation invocation,
                final List<Consumer<InvocationResult>> asyncInvocationResultConsumerList,
                final dev.getelements.elements.sdk.cluster.remote.InvocationErrorConsumer asyncInvocationErrorConsumer) {
            this.lastInvocation = invocation;
            return CompletableFuture.completedFuture(nextResult);
        }

        @Override public Subscription onClose(final Consumer<RemoteInvoker> remoteInvokerConsumer) {
            return () -> {};
        }

        @Override public Subscription onClose(final BiConsumer<Subscription, RemoteInvoker> bi) {
            return () -> {};
        }

        @Override public AsyncOperation invokeAsync(
                final Invocation invocation,
                final List<Consumer<InvocationResult>> asyncInvocationResultConsumerList,
                final dev.getelements.elements.sdk.cluster.remote.InvocationErrorConsumer asyncInvocationErrorConsumer) {
            throw new UnsupportedOperationException();
        }

        @Override public InstanceMetadata getInstanceMetadata() { return InstanceMetadata.DEFAULT; }

        @Override public Subscription onMetadataUpdate(final Consumer<InstanceMetadata> onMetadata) {
            return () -> {};
        }

        @Override public Subscription onMetadataUpdate(final BiConsumer<Subscription, InstanceMetadata> onMetadata) {
            return () -> {};
        }

        @Override public void requestInstanceMetadata() {}

    }

}
