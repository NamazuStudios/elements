package dev.getelements.elements.cluster.client;

import dev.getelements.elements.sdk.cluster.address.RemoteElementAddress;
import dev.getelements.elements.sdk.cluster.remote.RemoteElement;
import dev.getelements.elements.sdk.cluster.remote.RemoteElementRegistry;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvoker;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry;
import dev.getelements.elements.sdk.cluster.remote.exception.RoutingException;
import dev.getelements.elements.sdk.cluster.remote.proxy.ProxyBuilder;
import dev.getelements.elements.sdk.cluster.remote.record.RemoteElementRecord;
import dev.getelements.elements.sdk.cluster.remote.record.RemoteServiceRecord;
import dev.getelements.elements.sdk.record.ElementServiceKey;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The client-side implementation of {@link RemoteElementRegistry}: the remote analog of
 * {@code ElementRegistry}, through which an Element (or any other code on this node) obtains a
 * proxy for a service hosted on another instance of the cluster.
 *
 * <p>{@link #find(RemoteElementAddress)} resolves the best connected {@link RemoteInvoker} for
 * the address's {@code RemoteInstanceSelector} through the {@link RemoteInvokerRegistry} — dialing
 * on demand if the peer is known but not yet connected — and returns a {@link StandardRemoteElement}
 * that builds dynamic proxies dispatching through that invoker. If no peer can satisfy the selector,
 * the lookup returns {@link Optional#empty()} rather than throwing, matching the registry contract.
 *
 * <p>The returned element's {@linkplain RemoteElement#getElementRecord() record} reflects only what
 * this side knows: it is empty until a proxy interface is requested, at which point the requested
 * service's {@code @RemotelyInvokable} surface is reflected and folded in. The authoritative
 * surface lives on the hosting node; a wire-visible advertisement (extending the
 * {@code INSTANCE_METADATA} payload) is future work tracked in the design notebook.
 */
public class StandardRemoteElementRegistry implements RemoteElementRegistry {

    private final RemoteInvokerRegistry remoteInvokerRegistry;

    public StandardRemoteElementRegistry(final RemoteInvokerRegistry remoteInvokerRegistry) {
        this.remoteInvokerRegistry = remoteInvokerRegistry;
    }

    @Override
    public Optional<RemoteElement> find(final RemoteElementAddress address) {

        final RemoteInvoker invoker;

        try {
            // Resolves the best connected invoker for the selector, dialing on demand. A peer
            // that cannot host the selector raises RoutingException; the registry contract maps
            // that to an empty lookup.
            invoker = remoteInvokerRegistry.getBestRemoteInvoker(address.instance());
        } catch (final RoutingException noSuchPeer) {
            return Optional.empty();
        }

        return Optional.of(new StandardRemoteElement(address, invoker));

    }

    /**
     * A {@link RemoteElement} bound to one {@link RemoteElementAddress} and one connected
     * {@link RemoteInvoker}. Proxies dispatch remotely; the record accumulates the surfaces of
     * the services that have been proxied on this side.
     */
    public static class StandardRemoteElement implements RemoteElement {

        private final RemoteElementAddress address;

        private final RemoteInvoker invoker;

        private final AtomicReference<RemoteElementRecord> elementRecord;

        public StandardRemoteElement(final RemoteElementAddress address, final RemoteInvoker invoker) {
            this.address = address;
            this.invoker = invoker;
            this.elementRecord = new AtomicReference<>(new RemoteElementRecord(address, List.of()));
        }

        @Override
        public RemoteElementRecord getElementRecord() {
            return elementRecord.get();
        }

        @Override
        public <ProxyT> ProxyBuilder<ProxyT> getProxy(final ElementServiceKey<ProxyT> key) {

            final var serviceType = key.type();

            // Fold the requested service's remotely-invokable surface into the record, so the
            // record reflects every service this side has proxied for this element.
            elementRecord.updateAndGet(current -> {
                final var serviceAddress = key.isNamed()
                        ? address.withService(serviceType.getName(), key.name())
                        : address.withService(serviceType.getName());
                final var serviceRecord = RemoteServiceRecord.from(serviceAddress, serviceType);
                final var services = current.services().stream()
                        .filter(existing -> !existing.address().equals(serviceRecord.address()))
                        .toList();
                return new RemoteElementRecord(address, List.copyOf(concat(services, serviceRecord)));
            });

            return new StandardProxyBuilder<>(address, key)
                    .withHandlersForRemoteInvoker(invoker)
                    .withSharedMethodHandleCache();

        }

        private static List<RemoteServiceRecord> concat(
                final List<RemoteServiceRecord> services,
                final RemoteServiceRecord serviceRecord) {
            final var result = new ArrayList<RemoteServiceRecord>(services.size() + 1);
            result.addAll(services);
            result.add(serviceRecord);
            return List.copyOf(result);
        }

    }

}
