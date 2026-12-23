package dev.getelements.elements.sdk.test;

import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.annotation.ElementEventConsumer;
import dev.getelements.elements.sdk.record.ElementEventConsumerRecord;
import dev.getelements.elements.sdk.record.ElementEventKey;
import dev.getelements.elements.sdk.record.ElementServiceKey;
import org.testng.annotations.Test;

import java.lang.reflect.Method;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Regression coverage for the cross-element event-dispatch failure (namazu-cloud-element#674,
 * found live on stage 2026-12-21): {@link ElementEventConsumerRecord#isDirectDispatch()} required
 * the consumer's single parameter to be <b>exactly</b> {@link Event}. Consumers declaring a
 * <i>subtype</i> — the documented "direct dispatch mode" where a consumer takes the concrete typed
 * event record (e.g. {@code onPaymentMethodAttached(StripePaymentMethodAttachedEvent)}) — silently
 * fell into parameter matching, where a typed event record's {@link Event#getEventArguments()
 * arguments} (its field values) can never produce the consumer's parameter type. The consumer was
 * therefore registered, the event published, and the dispatch silently no-oped — no error anywhere.
 */
public class ElementEventConsumerRecordTest {

    /** A typed event subtype — the shape every element's typed event records use. */
    public static class TypedEvent implements Event {
        @Override
        public String getEventName() {
            return "typed.event";
        }

        @Override
        public java.util.List<Object> getEventArguments() {
            return java.util.List.of();
        }
    }

    public static class Consumers {

        @ElementEventConsumer("direct.exact")
        public void directExact(Event event) {
        }

        @ElementEventConsumer("direct.subtype")
        public void directSubtype(TypedEvent event) {
        }

        @ElementEventConsumer("parameter.matched")
        public void parameterMatched(String value) {
        }

        @ElementEventConsumer("parameter.matched.two")
        public void parameterMatchedTwo(String one, String two) {
        }
    }

    private static ElementEventConsumerRecord<Consumers> consumer(final String methodName) throws Exception {
        return consumer(methodName, paramType(methodName));
    }

    private static Class<?> paramType(final String methodName) {
        return switch (methodName) {
            case "directExact" -> Event.class;
            case "directSubtype" -> TypedEvent.class;
            case "parameterMatched" -> String.class;
            case "parameterMatchedTwo" -> String.class; // first of two; reflection below picks the two-arg form
            default -> String.class;
        };
    }

    private static ElementEventConsumerRecord<Consumers> consumer(final String methodName, final Class<?> ignored) throws Exception {
        final var method = switch (methodName) {
            case "parameterMatchedTwo" -> Consumers.class.getMethod(methodName, String.class, String.class);
            case "directExact" -> Consumers.class.getMethod(methodName, Event.class);
            case "directSubtype" -> Consumers.class.getMethod(methodName, TypedEvent.class);
            default -> Consumers.class.getMethod(methodName, String.class);
        };
        // via = the Consumers service itself: the record's service key is only used by the
        // dispatcher to resolve the consuming instance; isDirectDispatch() reads only the method.
        final var key = ElementEventKey.from(
                new ElementServiceKey<>(Consumers.class, ""),
                (ElementEventConsumer) method.getAnnotation(ElementEventConsumer.class));
        return new ElementEventConsumerRecord<>(key, method);
    }

    @Test
    public void exactEventParameterIsDirectDispatch() throws Exception {
        assertTrue(consumer("directExact").isDirectDispatch());
    }

    @Test
    public void typedEventSubtypeParameterIsDirectDispatch() throws Exception {
        // The #674 fix: a consumer declaring the concrete typed event record must be dispatched
        // directly (the invocation passes the event object itself, whose runtime type is the
        // declared subtype). Under the old exact-type check this was silently parameter-matched
        // and never fired.
        assertTrue(consumer("directSubtype").isDirectDispatch());
    }

    @Test
    public void singleNonEventParameterIsParameterMatched() throws Exception {
        assertFalse(consumer("parameterMatched").isDirectDispatch());
    }

    @Test
    public void multiParameterConsumerIsParameterMatched() throws Exception {
        assertFalse(consumer("parameterMatchedTwo").isDirectDispatch());
    }

}
