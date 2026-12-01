package dev.getelements.elements.cluster.client;

import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceHostInfo;
import dev.getelements.elements.sdk.util.ConcurrentDequePublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

import static java.util.Collections.unmodifiableSet;

/**
 * An {@link InstanceDiscoveryService} backed by a fixed, operator-supplied set of instance
 * addresses. Publishes a discovery event for each configured host on {@link #start()} and
 * supports manual re-announcement via {@link #rediscoverAll()}. Intended for tests, local
 * multi-node development, and deployments where a static inventory is preferred over DNS SRV.
 */
public class StaticInstanceDiscoveryService implements InstanceDiscoveryService {

    private static final Logger logger = LoggerFactory.getLogger(StaticInstanceDiscoveryService.class);

    private final Object lock = new Object();

    private final Set<String> addresses = new LinkedHashSet<>();

    private final Set<InstanceHostInfo> knownHosts = new LinkedHashSet<>();

    private final ConcurrentDequePublisher<InstanceHostInfo> onDiscovery =
            new ConcurrentDequePublisher<>(StaticInstanceDiscoveryService.class);

    private final ConcurrentDequePublisher<InstanceHostInfo> onUndiscovery =
            new ConcurrentDequePublisher<>(StaticInstanceDiscoveryService.class);

    private volatile boolean started;

    /**
     * Creates the service with the supplied instance addresses.
     *
     * @param addresses the ws[s]://host[:port][/path] addresses of the known instances
     */
    public StaticInstanceDiscoveryService(final Collection<String> addresses) {
        this.addresses.addAll(addresses);
    }

    /**
     * Publishes a discovery event for every configured address. Idempotent — already-known hosts
     * are not re-announced.
     */
    public void start() {
        synchronized (lock) {
        try {
            if (started) return;
            started = true;
            for (final var address : addresses) {
                final var hostInfo = new StaticInstanceHostInfo(address);
                if (knownHosts.add(hostInfo)) {
                    logger.debug("Discovered instance: {}", address);
                    onDiscovery.publish(hostInfo);
                }
            }
        } finally {
            }
        }
    }

    /**
     * Re-announces every configured address (used after e.g. a registry-wide prune).
     */
    public void rediscoverAll() {
        synchronized (lock) {
        try {
            for (final var address : addresses) {
                final var hostInfo = new StaticInstanceHostInfo(address);
                if (knownHosts.add(hostInfo)) {
                    logger.debug("Rediscovered instance: {}", address);
                    onDiscovery.publish(hostInfo);
                }
            }
        } finally {
            }
        }
    }

    /**
     * Drops a host from the known set and publishes its undiscovery event.
     *
     * @param address the address to forget
     */
    public void undiscover(final String address) {
        synchronized (lock) {
        try {
            final var it = knownHosts.iterator();
            while (it.hasNext()) {
                if (it.next().address().equals(address)) {
                    it.remove();
                    onUndiscovery.publish(new StaticInstanceHostInfo(address));
                    return;
                }
            }
        } finally {
            }
        }
    }

    @Override
    public Collection<InstanceHostInfo> getKnownHosts() {
        synchronized (lock) {
        try {
            return unmodifiableSet(Set.copyOf(knownHosts));
        } finally {
            }
        }
    }

    @Override
    public Subscription subscribeToDiscovery(final Consumer<InstanceHostInfo> instanceHostInfoConsumer) {
        return onDiscovery.subscribe(instanceHostInfoConsumer);
    }

    @Override
    public Subscription subscribeToUndiscovery(final Consumer<InstanceHostInfo> instanceHostInfoConsumer) {
        return onUndiscovery.subscribe(instanceHostInfoConsumer);
    }

    @Override
    public void close() {
        synchronized (lock) {
        try {
            started = false;
            final var it = knownHosts.iterator();
            while (it.hasNext()) {
                final var host = it.next();
                it.remove();
                onUndiscovery.publish(host);
            }
        } finally {
            }
        }
    }

    /**
     * Immutable {@link InstanceHostInfo} carrying the pre-built connect address.
     */
    public record StaticInstanceHostInfo(String address) implements InstanceHostInfo {

        @Override
        public String toString() {
            return address;
        }

    }

}
