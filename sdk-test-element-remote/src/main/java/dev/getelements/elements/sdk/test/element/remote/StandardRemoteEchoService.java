package dev.getelements.elements.sdk.test.element.remote;

/**
 * The remote-echo service implementation served by the {@code sdk-test-element-remote} fixture
 * element. The {@code R:} marker is what the cluster-fabric gate test asserts on: it can only
 * have been produced by this class executing inside the worker node's hosted element.
 */
public class StandardRemoteEchoService implements RemoteEchoService {

    @Override
    public String echo(final String value) {
        return "R:" + value;
    }

}
