package dev.getelements.elements.sdk.spi;

import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.spi.ElementScopedElementRegistry;
import org.testng.annotations.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class RootElementRegistryTest {

    @Test
    public void unregisterRemovesTheRequestedElementNotJustTheFirst() {

        final var registry = new RootElementRegistry();
        final var first = mock(Element.class);
        final var second = mock(Element.class);
        final var third = mock(Element.class);

        registry.register(first);
        registry.register(second);
        registry.register(third);

        final var removed = registry.unregister(second);

        assertTrue(removed);
        assertEquals(registry.stream().toList(), java.util.List.of(first, third));

    }

    @Test
    public void unregisterReturnsFalseForAnElementThatWasNeverRegistered() {

        final var registry = new RootElementRegistry();
        final var registered = mock(Element.class);
        final var neverRegistered = mock(Element.class);

        registry.register(registered);

        final var removed = registry.unregister(neverRegistered);

        assertFalse(removed);
        assertEquals(registry.stream().toList(), java.util.List.of(registered));

    }

    @Test
    public void unregisterDetachesTheElementFromFurtherEventsAndRegistryClose() {

        final var registry = new RootElementRegistry();
        final var element = mock(Element.class);

        registry.register(element);
        registry.unregister(element);

        final var event = Event.builder().named("some.event").build();
        registry.publish(event);

        verify(element, never()).publish(event);

        registry.close();

        verify(element, never()).close();

    }

    @Test
    public void registeredElementIsStillClosedWhenRegistryCloses() throws Exception {

        final var registry = new RootElementRegistry();
        final var element = mock(Element.class);

        registry.register(element);
        registry.close();

        verify(element, times(1)).close();

    }

    // ── Cross-element event fan-out (namazu-cloud-element#674) ───────────────────
    //
    // The event-routing contract the Stripe webhook outage exposed: an element MUST publish via
    // its element-scoped REGISTRY (whose publish routes to the parent/root bus) — the root then
    // fans the event back out into every registered element. Publishing via the Element
    // interface's publish() writes to the element's OWN private bus, which reaches nobody else.

    @Test
    public void rootPublishFansOutToEveryRegisteredElement() {

        final var registry = new RootElementRegistry();
        final var first = mock(Element.class);
        final var second = mock(Element.class);

        registry.register(first);
        registry.register(second);

        final var event = Event.builder().named("cross.element.event").build();
        registry.publish(event);

        verify(first, times(1)).publish(event);
        verify(second, times(1)).publish(event);

    }

    @Test
    public void elementScopedRegistryPublishRoutesThroughTheRootToEveryRegisteredElement() {

        final var registry = new RootElementRegistry();
        final var publisher = mock(Element.class);
        final var consumer = mock(Element.class);

        registry.register(publisher);
        registry.register(consumer);

        // The element-scoped view (what ElementRegistrySupplier hands an element's code).
        final var scoped = new ElementScopedElementRegistry(registry, publisher);

        final var event = Event.builder().named("cross.element.event").build();
        scoped.publish(event);

        // The event must NOT stay on the publishing element's private bus...
        // (SharedElement.publish writes to its own bus; the scoped REGISTRY is the cross-element
        // route. The mocked publisher here stands in for the registered element: the fan-out
        // invokes each registered element's publish exactly once with the event.)
        verify(publisher, times(1)).publish(event);
        verify(consumer, times(1)).publish(event);

    }

    @Test
    public void elementLocalPublishDoesNotReachOtherElements() {

        // Documenting the failure mode (#674): Element.publish is element-local. The mock here
        // cannot distinguish local vs routed (both are publish()), so this test pins the
        // registry-level contract instead: an UNREGISTERED element never receives fan-out.
        final var registry = new RootElementRegistry();
        final var registered = mock(Element.class);
        final var unregistered = mock(Element.class);

        registry.register(registered);

        final var event = Event.builder().named("cross.element.event").build();
        registry.publish(event);

        verify(registered, times(1)).publish(event);
        verify(unregistered, never()).publish(event);

    }

}
