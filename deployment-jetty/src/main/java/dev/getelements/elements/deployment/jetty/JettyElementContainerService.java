package dev.getelements.elements.deployment.jetty;

import dev.getelements.elements.deployment.jetty.loader.Loader;
import dev.getelements.elements.sdk.annotation.ElementEventConsumer;
import dev.getelements.elements.sdk.annotation.ElementServiceReference;
import dev.getelements.elements.sdk.deployment.ElementContainerService;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService;
import dev.getelements.elements.sdk.deployment.ElementRuntimeService.RuntimeRecord;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.MutableElementRegistry;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.annotation.ElementDefaultAttribute;
import dev.getelements.elements.sdk.util.Monitor;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static dev.getelements.elements.sdk.deployment.ElementContainerService.ContainerStatus.*;

/**
 * Jetty implementation of {@link ElementContainerService} that polls the {@link ElementRuntimeService}
 * for active Element deployments and mounts them to the Jetty container using {@link Loader} implementations.
 */
public class JettyElementContainerService implements ElementContainerService {

    private static final Logger logger = LoggerFactory.getLogger(JettyElementContainerService.class);

    @ElementDefaultAttribute(value = "10", description = "Poll interval in seconds for checking runtime changes.")
    public static final String POLL_INTERVAL_SECONDS = "dev.getelements.elements.container.poll.interval.seconds";

    private final Lock lock = new ReentrantLock();

    private final Map<String, ActiveContainer> activeContainers = new HashMap<>();

    private Set<Loader> loaders;

    private int pollIntervalSeconds;

    private ScheduledExecutorService scheduler;

    private ElementRuntimeService elementRuntimeService;

    private ElementRegistry rootElementRegistry;

    @Override
    public void start() {
        try (var mon = Monitor.enter(lock)) {

            if (scheduler != null) {
                throw new IllegalStateException("Already started");
            }

            // Create scheduler with daemon thread
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                final var thread = new Thread(r, "element-container-service");
                thread.setDaemon(true);
                return thread;
            });

            // Run initial sync immediately
            scheduler.execute(this::safeSync);

            // Schedule periodic synchronization
            scheduler.scheduleAtFixedRate(
                    this::safeSync,
                    pollIntervalSeconds,
                    pollIntervalSeconds,
                    TimeUnit.SECONDS
            );

            logger.info("JettyElementContainerService started with poll interval of {} seconds", pollIntervalSeconds);

        }
    }

    @Override
    public void stop() {
        try (var mon = Monitor.enter(lock)) {
            if (scheduler == null) {
                logger.warn("JettyElementContainerService not started");
                return;
            }

            logger.info("Stopping JettyElementContainerService...");

            // Shutdown scheduler
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(30, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException ex) {
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
            scheduler = null;

            // Unmount all active containers
            final var deploymentIds = new ArrayList<>(activeContainers.keySet());
            for (final String deploymentId : deploymentIds) {
                try {
                    doUnmount(deploymentId);
                } catch (Exception ex) {
                    logger.error("Error unmounting deployment {} during shutdown", deploymentId, ex);
                }
            }

            logger.info("JettyElementContainerService stopped");
        }
    }

    @Override
    public List<ContainerRecord> getActiveContainers() {
        try (var mon = Monitor.enter(lock)) {
            return activeContainers.values()
                    .stream()
                    .map(active -> {
                        // Override status to LOADING if any loader still has background work
                        // in progress for any element in this container (e.g. async Jersey start).
                        final var status = active.status() != FAILED
                                && active.elements().stream().anyMatch(
                                        e -> getLoaders().stream().anyMatch(l -> l.hasPendingWork(e)))
                                ? LOADING
                                : active.status();
                        return new ContainerRecord(
                                active.runtime(),
                                status,
                                active.uris(),
                                active.logs(),
                                active.warnings(),
                                active.errors(),
                                active.elements()
                        );
                    })
                    .toList();
        }
    }

    /**
     * Safe wrapper around sync that catches all exceptions.
     */
    private void safeSync() {
        try {
            sync();
        } catch (Exception ex) {
            logger.error("Error during container synchronization", ex);
        }
    }

    /**
     * Event consumer for RuntimeLoaded events from ElementRuntimeService.
     * Immediately mounts the container when a runtime is loaded.
     */
    @ElementEventConsumer(
            value = ElementRuntimeService.RUNTIME_LOADED,
            via = @ElementServiceReference(ElementContainerService.class)
    )
    public void onRuntimeLoaded(final ElementRuntimeService.RuntimeRecord runtimeRecord) {

        final var status = runtimeRecord.status();
        final var deploymentId = runtimeRecord.deployment().id();

        ContainerRecord mountedRecord = null;

        try (var mon = Monitor.enter(lock)) {

            logger.info("Received RuntimeLoaded event for deployment: {}", deploymentId);

            // Skip failed runtimes
            if (status == ElementRuntimeService.RuntimeStatus.FAILED) {
                logger.debug("Skipping failed runtime: {}", deploymentId);
                return;
            }

            // Check if already mounted
            final var existing = activeContainers.get(deploymentId);
            if (existing != null) {
                if (existing.runtime().deployment().version() == runtimeRecord.deployment().version()) {
                    logger.debug("Container already mounted at current version for deployment: {}, skipping event-driven mount", deploymentId);
                    return;
                }
                logger.info("Container mounted at stale version for deployment: {}, remounting", deploymentId);
                doUnmount(deploymentId);
            }

            // Mount the new runtime
            try {
                doMount(runtimeRecord);
                logger.info("Mounted container in response to RuntimeLoaded event: {}", deploymentId);

                // Capture the mounted container for event publishing
                final var active = activeContainers.get(deploymentId);
                if (active != null) {
                    mountedRecord = new ContainerRecord(
                            active.runtime(),
                            active.status(),
                            active.uris(),
                            active.logs(),
                            active.warnings(),
                            active.errors(),
                            active.elements()
                    );
                }
            } catch (Exception ex) {
                logger.error("Failed to mount container for deployment: {}", deploymentId, ex);
            }
        }

        // Publish event OUTSIDE the lock
        if (mountedRecord != null) {
            publishContainerMounted(mountedRecord);
        }

    }

    /**
     * Event consumer for RuntimeUnloaded events from ElementRuntimeService.
     * Immediately unmounts the container when a runtime is unloaded.
     */
    @ElementEventConsumer(
            value = ElementRuntimeService.RUNTIME_UNLOADED,
            via = @ElementServiceReference(ElementContainerService.class)
    )
    public void onRuntimeUnloaded(final String deploymentId) {
        boolean unmounted = false;

        // Decide whether the mounted container must retire BEFORE acquiring the container lock: the
        // decision needs the runtime service's active runtimes. On a hot reload the unload event fires
        // while (or before) the new version loads, so the mounted container is the OLD generation whose
        // elements were already closed -- it must be unmounted NOW, before the new version's load, not
        // when the new version mounts. Retaining it leaves requests routing to handlers whose
        // classloaders are closed for the entire load window (#209).
        final var activeRuntimes = getElementRuntimeService().getActiveRuntimes();

        try (var mon = Monitor.enter(lock)) {
            logger.info("Received RuntimeUnloaded event for deployment: {}", deploymentId);

            final var existing = activeContainers.get(deploymentId);
            if (existing == null) {
                logger.debug("No container found for unloaded deployment: {}", deploymentId);
                return;
            }

            final var mountedVersion = existing.runtime().deployment().version();

            if (shouldRetainMountedContainer(activeRuntimes, deploymentId, mountedVersion)) {
                logger.debug("Deployment {} was reloaded and the mounted container is already the current "
                        + "generation (version {}); skipping event-driven unmount", deploymentId, mountedVersion);
                return;
            }

            try {
                doUnmount(deploymentId);
                logger.info("Unmounted container in response to RuntimeUnloaded event: {} "
                        + "(mounted version {}; active runtime version {})",
                        deploymentId, mountedVersion, activeRuntimes.stream()
                                .filter(r -> r.deployment().id().equals(deploymentId))
                                .map(r -> r.deployment().version())
                                .findFirst().orElse(-1L));
                unmounted = true;
            } catch (Exception ex) {
                logger.error("Failed to unmount container for deployment: {}", deploymentId, ex);
            }
        }

        // Publish event OUTSIDE the lock
        if (unmounted) {
            publishContainerUnmounted(deploymentId);
        }
    }

    /**
     * Whether a {@code RUNTIME_UNLOADED} event should leave the currently mounted container in place. The
     * mounted container is retained only when it <b>is</b> the runtime service's current generation: a live
     * (non-{@link RuntimeStatus#FAILED}) runtime record exists for the deployment <i>at the same version as
     * the mounted container</i>. That is the event-reordering case where a reload's fresh mount already
     * replaced the old container before the unload event was processed.
     * <p>
     * Any other state means the mounted container is <b>stale</b> and must retire immediately:
     * <ul>
     *     <li>no active runtime (deployment deleted, or the unload event processed before the new version
     *     loads) -- the old generation's elements were already closed, so the mounted handlers are serving
     *     from closed classloaders;</li>
     *     <li>a live runtime at a <i>different</i> version -- a reload completed (or is in flight) and the
     *     mounted container is the previous generation (#209: the old handlers must stop routing at unload
     *     time, not when the new version mounts, which can be minutes later);</li>
     *     <li>a {@code FAILED} runtime -- on a failed reload the old container's elements were already
     *     closed, so the stale container must be unmounted rather than kept serving.</li>
     * </ul>
     *
     * @param activeRuntimes the runtime service's current records
     * @param deploymentId   the deployment ID from the unload event
     * @param mountedVersion the version of the currently mounted container
     * @return true if the mounted container should be left in place
     */
    static boolean shouldRetainMountedContainer(final List<RuntimeRecord> activeRuntimes,
                                                final String deploymentId,
                                                final long mountedVersion) {
        return activeRuntimes
                .stream()
                .anyMatch(r -> r.deployment().id().equals(deploymentId)
                        && r.status() != ElementRuntimeService.RuntimeStatus.FAILED
                        && r.deployment().version() == mountedVersion);
    }

    /**
     * Synchronizes container state with runtime state.
     */
    private void sync() {

        // Fetch the active runtimes BEFORE taking the container lock: getActiveRuntimes() acquires the
        // runtime service's lock, and reconcile() holds that lock while publishing RUNTIME_UNLOADED -- whose
        // handler acquires this container lock. Fetching under the lock made the two locks acquirable in
        // opposite orders by the container poller and the reconcile scheduler -- a textbook ABBA deadlock
        // that a busy hot-reload sequence (four deployments swapping back-to-back) hits reliably (#209).
        // The fetched snapshot may be moments stale by the time the lock is acquired; harmless for a
        // 10-second reconciliation loop.
        final List<RuntimeRecord> activeRuntimes = getElementRuntimeService().getActiveRuntimes();

        try (var mon = Monitor.enter(lock)) {

            logger.debug("Starting container synchronization...");

            // Build set of deployment IDs from runtimes. FAILED runtimes are excluded: their container (if any
            // survived from a previous version) must be unmounted below, since the reload path already closed
            // the old elements — keeping the container mounted would serve stale classes (#209).
            final var runtimeDeploymentIds = new HashSet<String>();
            for (final var runtime : activeRuntimes) {

                // Skip failed runtimes
                if (runtime.status() == ElementRuntimeService.RuntimeStatus.FAILED) {
                    logger.debug("Skipping failed runtime: {}", runtime.deployment().id());
                    continue;
                }

                runtimeDeploymentIds.add(runtime.deployment().id());
            }

            // Process each runtime
            for (final var runtime : activeRuntimes) {
                final var deploymentId = runtime.deployment().id();

                // Skip failed runtimes
                if (runtime.status() == ElementRuntimeService.RuntimeStatus.FAILED) {
                    continue;
                }

                final var active = activeContainers.get(deploymentId);

                if (active == null) {
                    // New runtime - mount it
                    try {
                        doMount(runtime);
                        logger.info("Mounted deployment: {}", deploymentId);
                    } catch (Exception ex) {
                        logger.error("Failed to mount deployment: {}", deploymentId, ex);
                    }
                } else if (active.runtime().deployment().version() != runtime.deployment().version()) {
                    // Version changed - remount
                    try {
                        doUnmount(deploymentId);
                        doMount(runtime);
                        logger.info("Remounted deployment: {} (version {} -> {})",
                                deploymentId,
                                active.runtime().deployment().version(),
                                runtime.deployment().version());
                    } catch (Exception ex) {
                        logger.error("Failed to remount deployment: {}", deploymentId, ex);
                    }
                } else {
                    logger.debug("Deployment {} does not need remounting", deploymentId);
                }
            }

            // Unmount containers no longer in runtime
            final var activeIds = new ArrayList<>(activeContainers.keySet());

            for (final String activeId : activeIds) {
                if (!runtimeDeploymentIds.contains(activeId)) {
                    try {
                        doUnmount(activeId);
                        logger.info("Unmounted deployment: {}", activeId);
                    } catch (Exception ex) {
                        logger.error("Failed to unmount deployment: {}", activeId, ex);
                    }
                }
            }

            logger.debug("Container synchronization complete. Active containers: {}", activeContainers.size());
        }
    }

    /**
     * Mounts a runtime to the container.
     */
    private void doMount(final RuntimeRecord runtime) {
        final var deploymentId = runtime.deployment().id();
        final var uris = new TreeSet<URI>();
        final var logs = new ArrayList<String>();
        final var warnings = new ArrayList<String>();
        final var errors = new ArrayList<Throwable>();
        final var elements = new ArrayList<Element>();

        logs.add("Starting container mount for deployment " + deploymentId);

        try {
            // Identity set to deduplicate elements across multiple loaders that may report the same element.
            final var seenElements = Collections.newSetFromMap(new IdentityHashMap<>());

            // Create pending deployment context
            final var pending = new Loader.PendingDeployment(
                    uris::add,
                    logs::add,
                    warnings::add,
                    errors::add,
                    element -> { if (seenElements.add(element)) elements.add(element); }
            );

            // Run all loaders
            getLoaders().forEach(loader -> {
                try {
                    loader.load(pending, runtime);
                } catch (Throwable th) {
                    pending.error(th);
                }
            });

            // Determine status
            ContainerStatus status = CLEAN;
            if (!warnings.isEmpty()) {
                status = WARNINGS;
            }

            if (!errors.isEmpty()) {
                status = UNSTABLE;
            }

            logs.add("Container mount completed with status: " + status);

            // Track active container
            final var active = new ActiveContainer(
                    runtime,
                    status,
                    Set.copyOf(uris),
                    logs,
                    warnings,
                    errors,
                    elements
            );

            activeContainers.put(deploymentId, active);

            // Register every deployment-loaded element on the root registry so the root's
            // event fan-out reaches them. The registry's register() subscribes the root bus
            // to each registered element's publish() — without this, a deployment element's
            // events stay on its own element-local bus and OTHER elements' consumers
            // (@ElementEventConsumer across elements, e.g. the Stripe webhook handler in
            // namazu-cloud-element) never fire. Unregistered elements are still fully
            // functional for REST/WebSocket serving; only cross-element events are affected.
            // Registration failures are logged per element and never fail the mount.
            for (final var element : elements) {
                try {
                    getMutableRootRegistry().register(element);
                } catch (Exception ex) {
                    logger.error("Failed to register element {} on the root registry; "
                            + "cross-element event consumers will not receive its events",
                            elementName(element),
                            ex
                    );
                }
            }

        } catch (Exception ex) {
            warnings.add("Container mount failed: " + ex.getMessage());
            errors.add(ex);

            // Store failed container
            final var failedContainer = new ActiveContainer(
                    runtime,
                    FAILED,
                    Set.of(),
                    logs,
                    warnings,
                    errors,
                    elements
            );

            activeContainers.put(deploymentId, failedContainer);
        }
    }

    /**
     * Unmounts a container.
     */
    private void doUnmount(final String deploymentId) {

        final var active = activeContainers.remove(deploymentId);

        if (active != null) {

            // Unregister the container's elements from the root registry — the counterpart of
            // the doMount registration (hot reloads load fresh SharedElement instances, so the
            // old generation must be removed from the root's fan-out or events would route
            // into closed elements).
            for (final var element : active.elements()) {
                try {
                    getMutableRootRegistry().unregister(element);
                } catch (Exception ex) {
                    logger.error("Failed to unregister element {} from the root registry",
                            elementName(element),
                            ex
                    );
                }
            }

            // Unload handlers from all loaders
            for (final Loader loader : getLoaders()) {
                try {
                    loader.unload(active.runtime());
                } catch (Exception ex) {
                    logger.error("Error unloading handlers for deployment {} from loader {}",
                            deploymentId,
                            loader.getClass().getSimpleName(),
                            ex
                    );
                }
            }

            logger.info("Unmounted container for deployment {}", deploymentId);

        }
    }

    public ElementRuntimeService getElementRuntimeService() {
        return elementRuntimeService;
    }

    @Inject
    public void setElementRuntimeService(final ElementRuntimeService elementRuntimeService) {
        this.elementRuntimeService = elementRuntimeService;
    }

    public Set<Loader> getLoaders() {
        return loaders;
    }

    @Inject
    public void setLoaders(final Set<Loader> loaders) {
        this.loaders = loaders;
    }

    public int getPollIntervalSeconds() {
        return pollIntervalSeconds;
    }

    @Inject
    public void setPollIntervalSeconds(@Named(POLL_INTERVAL_SECONDS) final int pollIntervalSeconds) {
        this.pollIntervalSeconds = pollIntervalSeconds;
    }


    private MutableElementRegistry getMutableRootRegistry() {
        return (MutableElementRegistry) getRootElementRegistry();
    }

    private String elementName(final Element element) {
        try {
            return element.getElementRecord().definition().name();
        } catch (Exception ex) {
            return "<unknown>";
        }
    }

    public ElementRegistry getRootElementRegistry() {
        return rootElementRegistry;
    }

    @Inject
    public void setRootElementRegistry(@Named(dev.getelements.elements.sdk.ElementRegistry.ROOT) final ElementRegistry rootElementRegistry) {
        this.rootElementRegistry = rootElementRegistry;
    }

    /**
     * Publishes ContainerMounted event with the container record.
     * NOTE: Should be called OUTSIDE the lock to prevent double-locking.
     */
    private void publishContainerMounted(final ContainerRecord record) {
        try {
            final var event = Event.builder()
                    .named(ElementContainerService.CONTAINER_MOUNTED)
                    .argument(record.runtime().deployment().id())
                    .argument(record.status())
                    .argument(record)
                    .build();
            getRootElementRegistry().publish(event);
            logger.debug("Published container mounted event for deployment: {}",
                    record.runtime().deployment().id());
        } catch (Exception ex) {
            logger.error("Failed to publish container mounted event for deployment: {}",
                    record.runtime().deployment().id(), ex);
        }
    }

    /**
     * Publishes ContainerUnmounted event with the deployment ID.
     * NOTE: Should be called OUTSIDE the lock to prevent double-locking.
     */
    private void publishContainerUnmounted(final String deploymentId) {
        try {
            final var event = Event.builder()
                    .named(ElementContainerService.CONTAINER_UNMOUNTED)
                    .argument(deploymentId)
                    .build();
            getRootElementRegistry().publish(event);
            logger.debug("Published container unmounted event for deployment: {}", deploymentId);
        } catch (Exception ex) {
            logger.error("Failed to publish container unmounted event for deployment: {}", deploymentId, ex);
        }
    }

    /**
     * Tracks an active container's state.
     */
    private record ActiveContainer(
            RuntimeRecord runtime,
            ContainerStatus status,
            Set<URI> uris,
            List<String> logs,
            List<String> warnings,
            List<Throwable> errors,
            List<Element> elements
    ) {
        ActiveContainer {
            uris = uris != null ? Set.copyOf(uris) : Set.of();
            logs = logs != null ? List.copyOf(logs) : List.of();
            warnings = warnings != null ? List.copyOf(warnings) : List.of();
            errors = errors != null ? List.copyOf(errors) : List.of();
            elements = elements != null ? List.copyOf(elements) : List.of();
        }
    }

}
