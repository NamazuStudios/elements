package dev.getelements.elements.cluster.common.kryo;

import java.io.Serializable;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;

import static java.lang.String.format;

public final class KryoThrowableContainer implements Serializable {

    private String className;

    private String message;

    private KryoThrowableContainer cause;

    private List<KryoStackTraceElementContainer> stackTrace;

    public KryoThrowableContainer() {}

    public KryoThrowableContainer(
            final String className,
            final String message,
            final List<KryoStackTraceElementContainer> stackTrace,
            final KryoThrowableContainer cause) {
        this.className = className;
        this.message = message;
        this.stackTrace = stackTrace;
        this.cause = cause;
    }

    public String getClassName() {
        return className;
    }

    public void setClassName(String className) {
        this.className = className;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public KryoThrowableContainer getCause() {
        return cause;
    }

    public void setCause(KryoThrowableContainer cause) {
        this.cause = cause;
    }

    public List<KryoStackTraceElementContainer> getStackTrace() {
        return stackTrace;
    }

    public void setStackTrace(List<KryoStackTraceElementContainer> stackTrace) {
        this.stackTrace = stackTrace;
    }

    public Throwable toThrowable(final ClassLoader classLoader) throws
            ClassNotFoundException,
            InvocationTargetException,
            InstantiationException,
            IllegalAccessException {

        final var cls = classLoader.loadClass(getClassName());

        if (!Throwable.class.isAssignableFrom(cls)) {
            throw new IllegalArgumentException(format("%s is not %s", cls.getName(), Throwable.class.getName()));
        }

        final var cause = getCause() == null
                ? null
                : getCause().toThrowable(classLoader);

        final var stackTraceContainers = getStackTrace() == null
                ? new ArrayList<KryoStackTraceElementContainer>()
                : getStackTrace();

        final var stackTrace = stackTraceContainers
                .stream()
                .map(KryoStackTraceElementContainer::toStackTraceElement)
                .toArray(StackTraceElement[]::new);

        final var throwable = instantiateThrowable(cls, cause);
        throwable.setStackTrace(stackTrace);

        return throwable;

    }

    /**
     * Instantiates the remote throwable, degrading gracefully across constructor shapes. Not every
     * {@link Throwable} class declares the preferred {@code (String, Throwable)} constructor —
     * {@code IllegalAccessException} is a prominent example — and a strict lookup turned any such
     * server-side error into a client-side decode failure that killed the whole session instead of
     * delivering the error. The fallback chain is {@code (String, Throwable)}, then
     * {@code (String)}, then the no-arg constructor, and finally a {@link RuntimeException}
     * carrying the remote class name, message, and cause — the error always arrives, even when the
     * exact exception type cannot be reconstructed.
     */
    private Throwable instantiateThrowable(final Class<?> cls, final Throwable cause) throws
            InvocationTargetException,
            IllegalAccessException {

        final var message = getMessage();

        for (final var parameters : new Class<?>[][] {
                {String.class, Throwable.class},
                {String.class}
        }) {
            try {
                final var constructor = cls.getConstructor(parameters);
                return (Throwable) constructor.newInstance(message, cause);
            } catch (final NoSuchMethodException ignored) {
                // Try the next constructor shape.
            } catch (final InstantiationException ignored) {
                // Abstract class — try the next shape or fall through to the wrapper.
            }
        }

        try {
            final var constructor = cls.getConstructor();
            return (Throwable) constructor.newInstance();
        } catch (final ReflectiveOperationException ignored) {
            // No usable constructor at all — fall through to the wrapper.
        }

        final var fallbackMessage = message == null
                ? format("Remote %s", cls.getName())
                : format("Remote %s: %s", cls.getName(), message);

        return new RuntimeException(fallbackMessage, cause);

    }

    public static KryoThrowableContainer from(final Throwable throwable) {

        final var message = throwable.getMessage();
        final var className = throwable.getClass().getName();
        final var stackTrace = throwable.getStackTrace() == null
                ? null
                : KryoStackTraceElementContainer.from(throwable.getStackTrace());

        final var cause = throwable.getCause() == null
                ? null
                : from(throwable.getCause());

        return new KryoThrowableContainer(className, message, stackTrace, cause);

    }

}
