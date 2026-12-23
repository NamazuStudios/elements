package dev.getelements.elements.cluster.client;

import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.cluster.address.RemoteInstanceSelector;
import dev.getelements.elements.sdk.cluster.id.DeploymentId;
import dev.getelements.elements.sdk.cluster.id.InstanceId;
import dev.getelements.elements.sdk.cluster.remote.InstanceRemoteInvoker;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvoker;
import dev.getelements.elements.sdk.cluster.remote.RemoteInvokerRegistry;
import dev.getelements.elements.sdk.cluster.remote.dto.InstanceMetadata;
import dev.getelements.elements.sdk.cluster.remote.exception.RoutingException;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceDiscoveryService;
import dev.getelements.elements.sdk.cluster.remote.service.local.InstanceHostInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static java.util.stream.Collectors.toList;

/**
 * The default {@link RemoteInvokerRegistry}: consumes an {@link InstanceDiscoveryService} feed,
 * owns one {@link InstanceRemoteInvoker} per discovered instance, and exposes the routing
 * snapshot.
 *
 * <h2>Peer lifecycle</h2>
 * <pre>
 *   discovery(host)            dial (lazy, coalesced)        handshake ok
 *  ┌──┐ ───────────────────▶ ┌────────────┐ ────────────────▶ ┌─────────┐
 *  └──┘                      │ DISCOVERED │                   │ DIALING │
 *                            └─────┬──────┘                   └────┬────┘
 *                              │ undiscovery                     │
 *                              ▼                                 ├── success ──▶ READY ─┐
 *                       ┌────────────┐                          │                     │
 *                       │  FORGOTTEN │                          ◀── fail/timeout ─────┤
 *                       └────────────┘                        ▼                     │
 *                                                            BACKOFF ◀──────────────┘
 *                                session closed / onClose event ──▶ PRUNED
 *                                (next use re-dials lazily)
 * </pre>
 *
 * Routing rules (per the design review):
 * <ul>
 *     <li><strong>Dial-on-demand with coalesced concurrent dials</strong> — only a READY peer
 *     hands out an invoker; concurrent first calls share one dial.</li>
 *     <li><strong>No outbox, no buffering</strong> — calls arriving while a peer is not READY fail
 *     fast with a {@link RoutingException}; the next call re-dials lazily.</li>
 *     <li><strong>Prune on close</strong> — the invoker's close event removes it from the routing
 *     snapshot; the peer returns to DISCOVERED and re-dials on next use.</li>
 *     <li><strong>Metadata-driven selection</strong> — peers in
 *     {@link InstanceMetadata.InstanceState#NOT_ACCEPTING_JOBS} are never selected; candidates are
 *     ordered by state (ACCEPTING before NEAR_CAPACITY), then by self-reported quality
 *     (lower = less loaded).</li>
 * </ul>
 */
public class StandardRemoteInvokerRegistry implements RemoteInvokerRegistry, AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(StandardRemoteInvokerRegistry.class);

    /**
     * Minimum delay before a failed dial may be retried, applied lazily on next use.
     */
    private static final long DIAL_RETRY_DELAY_MILLIS = 5000;

    /**
     * Handshake timeout applied to each peer dial.
     */
    private static final long DIAL_TIMEOUT_MILLIS = 10000;

    /**
     * Connects a peer's {@link InstanceRemoteInvoker} from its discovered address. Implemented by
     * the transport (the fabric invoker's {@code connect}).
     */
    public interface PeerConnectionFactory {
        InstanceRemoteInvoker connect(InstanceHostInfo hostInfo) throws Exception;
    }

    /**
     * Lifecycle state of a tracked peer.
     */
    public enum PeerState { DISCOVERED, DIALING, READY, BACKOFF, PRUNED, FORGOTTEN }

    /**
     * Internal per-peer record. Guards its own state transitions with the registry's per-peer
     * monitor; the invoker reference is published only in READY state.
     */
    private final class Peer {

        final InstanceHostInfo hostInfo;

        final AtomicReference<PeerState> state = new AtomicReference<>(PeerState.DISCOVERED);

        volatile InstanceRemoteInvoker invoker;

        volatile InstanceMetadata metadata = InstanceMetadata.DEFAULT;

        volatile long lastDialAttemptMillis;

        volatile Subscription metadataSubscription;

        volatile Subscription closeSubscription;

        private Peer(final InstanceHostInfo hostInfo) {
            this.hostInfo = hostInfo;
        }

        boolean matches(final RemoteInstanceSelector selector) {
            final var m = metadata;
            final var instanceId = selector.instanceId();
            final var deploymentId = selector.deploymentId();
            if (instanceId != null && !Objects.equals(instanceId, m.instanceId())) return false;
            if (deploymentId != null && (m.deployments() == null || !m.deployments().contains(deploymentId))) return false;
            return true;
        }

        void onMetadata(final InstanceMetadata newMetadata) {
            this.metadata = newMetadata;
        }

        void markReady(final InstanceRemoteInvoker connected) {
            this.invoker = connected;
            this.metadata = firstNonNull(connected.getInstanceMetadata(), InstanceMetadata.DEFAULT);
            this.metadataSubscription = connected.onMetadataUpdate(this::onMetadata);
            this.closeSubscription = connected.onClose(remoteInvoker -> onPeerClosed(this));
            this.state.set(PeerState.READY);
            // The attach race: the server's session-open push can arrive before this side's
            // message handler is installed, and this side's metadata request can arrive before
            // the server's session-open handlers are active — either half can be silently
            // dropped. If the seeded metadata carries no instance identity, explicitly request a
            // fresh answer over the now-fully-open session.
            if (this.metadata == InstanceMetadata.DEFAULT
                    || InstanceId.NULL_INSTANCE_ID.equals(this.metadata.instanceId())) {
                connected.requestInstanceMetadata();
            }
            logger.debug("Peer READY: {}", hostInfo.address());
        }

        void closeInvoker() {
            final var invoker = this.invoker;
            this.invoker = null;
            final var metadataSubscription = this.metadataSubscription;
            this.metadataSubscription = null;
            final var closeSubscription = this.closeSubscription;
            this.closeSubscription = null;
            if (metadataSubscription != null) metadataSubscription.unsubscribe();
            if (closeSubscription != null) closeSubscription.unsubscribe();
            if (invoker != null) {
                try {
                    invoker.close();
                } catch (Exception ex) {
                    logger.debug("Error closing invoker for {}", hostInfo.address(), ex);
                }
            }
        }

    }

    private final InstanceDiscoveryService instanceDiscoveryService;

    private final PeerConnectionFactory peerConnectionFactory;

    private final ExecutorService dialExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private final Map<InstanceHostInfo, Peer> peersByHost = new ConcurrentHashMap<>();

    private final Subscription discoverySubscription;

    private final Subscription undiscoverySubscription;

    /**
     * Creates the registry, subscribing to the supplied discovery service's feed. Callers must
     * start their discovery service (or call {@link #rediscover()}) for peers to appear.
     *
     * @param instanceDiscoveryService the discovery feed
     * @param peerConnectionFactory connects an {@link InstanceRemoteInvoker} from a host address
     */
    public StandardRemoteInvokerRegistry(
            final InstanceDiscoveryService instanceDiscoveryService,
            final PeerConnectionFactory peerConnectionFactory) {

        this.instanceDiscoveryService = instanceDiscoveryService;
        this.peerConnectionFactory = peerConnectionFactory;

        this.discoverySubscription = instanceDiscoveryService.subscribeToDiscovery(this::onDiscovery);
        this.undiscoverySubscription = instanceDiscoveryService.subscribeToUndiscovery(this::onUndiscovery);

    }

    /**
     * Announces every host the discovery service already knows, for feeds that populated before
     * this registry subscribed.
     */
    public void rediscover() {
        for (final var hostInfo : instanceDiscoveryService.getKnownHosts()) {
            onDiscovery(hostInfo);
        }
    }

    private void onDiscovery(final InstanceHostInfo hostInfo) {
        final var peer = new Peer(hostInfo);
        final var existing = peersByHost.putIfAbsent(hostInfo, peer);
        if (existing != null) {
            // Already tracked — a re-announcement is only interesting if the peer was forgotten.
            if (existing.state.get() == PeerState.FORGOTTEN) {
                existing.state.set(PeerState.DISCOVERED);
            }
            return;
        }
        logger.debug("Peer discovered: {}", hostInfo.address());
    }

    private void onUndiscovery(final InstanceHostInfo hostInfo) {
        final var peer = peersByHost.remove(hostInfo);
        if (peer == null) return;
        transition(peer, PeerState.FORGOTTEN);
        peer.closeInvoker();
        logger.debug("Peer forgotten: {}", hostInfo.address());
    }

    private void onPeerClosed(final Peer peer) {
        if (transition(peer, PeerState.PRUNED)) {
            peer.closeInvoker();
            logger.debug("Peer pruned (session closed): {}", peer.hostInfo.address());
        }
    }

    /**
     * Attempts an async dial for the peer, coalescing concurrent dials. Returns true if a dial was
     * newly initiated or is already in flight; false if the peer is not dialable right now.
     */
    private boolean dialIfDue(final Peer peer) {

        final var now = System.currentTimeMillis();

        if (peer.state.get() != PeerState.DISCOVERED
                && peer.state.get() != PeerState.PRUNED
                && peer.state.get() != PeerState.BACKOFF) {
            return peer.state.get() == PeerState.DIALING;
        }

        if (peer.state.get() == PeerState.BACKOFF && now - peer.lastDialAttemptMillis < DIAL_RETRY_DELAY_MILLIS) {
            return false;
        }

        if (!transition(peer, PeerState.DIALING)) return false;
        peer.lastDialAttemptMillis = now;

        dialExecutor.execute(() -> {
            try {
                final var invoker = peerConnectionFactory.connect(peer.hostInfo);
                if (transition(peer, PeerState.READY)) {
                    peer.markReady(invoker);
                } else {
                    // Peer was forgotten/pruned while dialing — discard the connection.
                    try { invoker.close(); } catch (Exception ignored) {}
                }
            } catch (Exception ex) {
                logger.warn("Dial failed for {}: {}", peer.hostInfo.address(), ex.toString());
                transition(peer, PeerState.BACKOFF);
            }
        });

        return true;

    }

    private boolean transition(final Peer peer, final PeerState to) {
        while (true) {
            final var from = peer.state.get();
            final var ok = switch (from) {
                case DISCOVERED -> to == PeerState.DIALING || to == PeerState.FORGOTTEN;
                case DIALING -> to == PeerState.READY || to == PeerState.BACKOFF || to == PeerState.FORGOTTEN;
                case READY -> to == PeerState.PRUNED || to == PeerState.FORGOTTEN;
                case BACKOFF -> to == PeerState.DIALING || to == PeerState.FORGOTTEN;
                case PRUNED -> to == PeerState.DIALING || to == PeerState.FORGOTTEN;
                case FORGOTTEN -> false;
            };
            if (!ok) return false;
            if (peer.state.compareAndSet(from, to)) return true;
        }
    }

    private List<Peer> matchingPeers(final RemoteInstanceSelector selector) {
        return peersByHost.values().stream().filter(p -> p.matches(selector)).collect(toList());
    }

    @Override
    public List<InstanceMetadata> getAllInstanceMetadata() {
        return peersByHost.values().stream().map(p -> p.metadata).collect(toList());
    }

    @Override
    public InstanceRemoteInvoker getBestRemoteInvoker(final RemoteInstanceSelector remoteInstanceSelector) {

        final var candidates = matchingPeers(remoteInstanceSelector).stream()
                .filter(p -> p.state.get() == PeerState.READY
                        && p.metadata.state() != InstanceMetadata.InstanceState.NOT_ACCEPTING_JOBS)
                .collect(toList());

        if (candidates.isEmpty()) {

            // Nothing READY — trigger lazy re-dials on dialable matches so the next call can
            // succeed, then fail fast per the no-buffering rule.
            for (final var peer : matchingPeers(remoteInstanceSelector)) {
                dialIfDue(peer);
            }

            throw new RoutingException(
                    "No connected remote invoker for selector " + remoteInstanceSelector.path()
                    + " (known peers: " + matchingPeers(remoteInstanceSelector).size() + ")");

        }

        final Comparator<Peer> byPreference = Comparator
                .comparing((Peer p) -> p.metadata.state() == InstanceMetadata.InstanceState.NEAR_CAPACITY ? 1 : 0)
                .thenComparingDouble(p -> p.metadata.quality());

        final var best = candidates.stream().min(byPreference)
                .orElseThrow(() -> new RoutingException("No candidate remote invoker."));

        return best.invoker;

    }

    @Override
    public List<InstanceRemoteInvoker> getAllRemoteInvokers(final RemoteInstanceSelector remoteInstanceSelector) {
        return matchingPeers(remoteInstanceSelector).stream()
                .filter(p -> p.state.get() == PeerState.READY)
                .map(p -> p.invoker)
                .filter(Objects::nonNull)
                .collect(toList());
    }

    /**
     * Number of peers currently in the supplied state (test/observability hook).
     */
    public long countInState(final PeerState state) {
        return peersByHost.values().stream().filter(p -> p.state.get() == state).count();
    }

    /**
     * Forces an async dial on every dialable peer (used after registry-wide events such as a
     * rediscovery sweep).
     */
    public void dialAll() {
        for (final var peer : peersByHost.values()) {
            dialIfDue(peer);
        }
    }

    @Override
    public void close() {
        discoverySubscription.unsubscribe();
        undiscoverySubscription.unsubscribe();
        for (final var peer : peersByHost.values()) {
            transition(peer, PeerState.FORGOTTEN);
            peer.closeInvoker();
        }
        peersByHost.clear();
        dialExecutor.shutdown();
    }

    private static <T> T firstNonNull(final T first, final T fallback) {
        return first != null ? first : fallback;
    }

}
