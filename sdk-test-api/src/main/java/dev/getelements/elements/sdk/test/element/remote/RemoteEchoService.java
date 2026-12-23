package dev.getelements.elements.sdk.test.element.remote;

import dev.getelements.elements.sdk.cluster.remote.annotation.Serialize;

/**
 * A remotely-invokable echo service for the cluster-fabric integration tests. Lives in the API
 * artifact so the element's classloader and the invoking node share the same type identity: the
 * cluster dispatcher resolves the service class <em>by name</em> through the element's own
 * classloader and reflects the {@code @Serialize}-annotated parameter to rebuild the wire
 * arguments, so only this interface's FQCN ever crosses the wire.
 */
public interface RemoteEchoService {

    /**
     * Echoes the value with an element-specific marker, proving the invocation executed inside
     * the worker's hosted element rather than locally.
     *
     * @param value the value to echo
     * @return the echoed value, prefixed with the element marker
     */
    String echo(@Serialize String value);

}
