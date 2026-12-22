package dev.getelements.elements.deployment.jetty;

import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.MutableElementRegistry;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService.RuntimeRecord;
import dev.getelements.elements.sdk.deployment.ElementContainerService.ContainerStatus;
import dev.getelements.elements.sdk.model.system.ElementDeployment;
import dev.getelements.elements.sdk.spi.RootElementRegistry;
import dev.getelements.elements.deployment.jetty.loader.Loader;
import org.mockito.ArgumentCaptor;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Regression coverage for the cross-element event-dispatch outage (namazu-cloud-element#674,
 * found live on stage 2026-12-21): {@link JettyElementContainerService#doMount} collected the
 * deployment's loaded {@link Element}s but never registered them on the root registry. The root
 * registry is what fans published events back out to every registered element — without the
 * registration, an element's events stayed on its own element-local bus and OTHER elements'
 * {@code @ElementEventConsumer} consumers never fired (the Stripe webhook handler consumed
 * nothing; billing readiness only ever worked via the auto-heal).
 *
 * The contract: mounting a runtime registers its elements on the root registry; unmounting
 * (hot reload or deployment deletion) unregisters them.
 */
public class JettyElementContainerServiceRootRegistrationTest {

    private RootElementRegistry rootRegistry;

    private JettyElementContainerService service;

    private Element element;

    private RuntimeRecord runtimeRecord;

    @BeforeMethod
    public void setUp() {

        rootRegistry = new RootElementRegistry();
        element = mock(Element.class);

        final var deployment = mock(ElementDeployment.class);
        when(deployment.id()).thenReturn("deployment-1");
        when(deployment.version()).thenReturn(91L);

        runtimeRecord = mock(RuntimeRecord.class);
        when(runtimeRecord.deployment()).thenReturn(deployment);
        when(runtimeRecord.status()).thenReturn(ElementRuntimeService.RuntimeStatus.CLEAN);
        when(runtimeRecord.elements()).thenReturn(List.of(element));

        // A hand-written stub loader (a Mockito mock would stub the DEFAULT interface methods
        // away — the container service calls the 2-arg default load, which iterates the record's
        // elements into the 3-arg one). The stub reports the element into the mount context,
        // exactly what the real loaders do via PendingDeployment.
        final var loader = new Loader() {
            @Override
            public void load(final PendingDeployment pending, final RuntimeRecord record, final Element element) {
                pending.elements().accept(element);
            }

            @Override
            public void load(final PendingDeployment pending, final RuntimeRecord record) {
                record.elements().forEach(e -> load(pending, record, e));
            }

            @Override
            public void unload(final RuntimeRecord record) {
            }

            @Override
            public void unload(final Element element) {
            }

            @Override
            public boolean hasPendingWork(final Element element) {
                return false;
            }
        };

        final var runtimeService = mock(ElementRuntimeService.class);
        when(runtimeService.getActiveRuntimes()).thenReturn(List.of());

        service = new JettyElementContainerService();
        service.setRootElementRegistry(rootRegistry);
        service.setLoaders(java.util.Set.of(loader));
        service.setElementRuntimeService(runtimeService);

    }

    private static RuntimeRecord sameDeployment() {
        // The unload path consults the runtime service's active runtimes; an empty list means
        // the deployment is gone (or the unload event races ahead of the reload) — the unmount
        // proceeds.
        return mock(RuntimeRecord.class);
    }

    @Test
    public void mountingARuntimeRegistersItsElementsOnTheRootRegistry() {

        service.onRuntimeLoaded(runtimeRecord);

        assertTrue(rootRegistry.stream().anyMatch(e -> e == element),
                "a mounted deployment's elements must be registered on the root registry "
                        + "so cross-element event fan-out reaches them");

    }

    @Test
    public void unmountingTheRuntimeUnregistersItsElements() {

        service.onRuntimeLoaded(runtimeRecord);
        service.onRuntimeUnloaded("deployment-1");

        assertFalse(rootRegistry.stream().anyMatch(e -> e == element),
                "an unmounted deployment's elements must leave the root registry's fan-out "
                        + "(a hot reload's fresh generation must not receive events routed to "
                        + "the closed old generation)");

    }

    @Test
    public void theRegistrationIsTheRootRegistryFanOutSubscription() {

        // Beyond membership: the registration must WIRE the root bus into the element, so an
        // event published on the root bus is delivered to the element. This is the mechanism
        // the #674 outage broke — membership alone is not the contract, delivery is.
        service.onRuntimeLoaded(runtimeRecord);

        assertTrue(rootRegistry.stream().anyMatch(e -> e == element));

        final var event = dev.getelements.elements.sdk.Event.builder()
                .named("cross.element.event")
                .build();

        rootRegistry.publish(event);

        final var captor = ArgumentCaptor.forClass(dev.getelements.elements.sdk.Event.class);
        org.mockito.Mockito.verify(element, org.mockito.Mockito.atLeastOnce()).publish(captor.capture());
        assertTrue(captor.getAllValues().contains(event),
                "an event published on the root registry must be delivered to the "
                        + "deployment element registered from its mount");

    }

}
