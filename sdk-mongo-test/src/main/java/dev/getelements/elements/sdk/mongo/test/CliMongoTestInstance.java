package dev.getelements.elements.sdk.mongo.test;

import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import dev.getelements.elements.sdk.model.exception.InternalException;
import dev.getelements.elements.sdk.util.Monitor;
import dev.getelements.elements.sdk.util.ShutdownHooks;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static java.lang.String.format;
import static java.lang.Thread.sleep;
import static java.util.UUID.randomUUID;

public abstract class CliMongoTestInstance implements MongoTestInstance {

    private static final Logger logger = LoggerFactory.getLogger(CliMongoTestInstance.class);

    private static final ShutdownHooks hooks = new ShutdownHooks(CliMongoTestInstance.class);

    private static final int CONNECT_POLLING_RATE = 1000;

    private static final int CONNECT_POLLING_CYCLES = 300;

    /**
     * Attempts for the replica-set initializer before giving up. Each attempt gets a fresh
     * initializer process after re-verifying that mongod answers the wire protocol.
     */
    private static final int INITIALIZE_ATTEMPTS = 5;

    protected final int port;

    protected final String version;

    private final Lock lock = new ReentrantLock();

    private String uuid;

    private Process process;

    private boolean running;

    public CliMongoTestInstance(final int port, final String version) {
        this.port = port;
        this.version = version;
    }

    @Override
    public void start() {

        uuid = format("%s_%s", getClass().getSimpleName(), randomUUID());

        try (var _m = Monitor.enter(lock)) {

            if (this.running) {
                logger.error("Already running.");
                throw new IllegalStateException("Already running.");
            }

            logger.info("Starting test mongo process via Docker.");

            final var uuid = format("%s_%s", getClass().getSimpleName(), randomUUID());
            final var process = newProcess(uuid);
            runProcess(process);

            hooks.add(this::close);
            waitForConnect(port);

            runInitializeProcess(uuid);

            waitForPrimary(port);
            this.uuid = uuid;
            this.process = process;
            this.running = true;

        } catch (IOException | InterruptedException ex) {
            throw new InternalException("Caught exception running Mongo Test Instance.", ex);
        }

    }

    /**
     * Runs the replica-set initializer, retrying transient failures. A pre-initiation replica-set
     * member refuses connections until its own boot completes; {@link #waitForConnect(int)} has
     * already verified the wire protocol by then, but the initializer can still lose a race with
     * the final moments of mongod startup inside the container. A non-zero exit here previously
     * left the instance un-initiated, and every subsequent write failed with a confusing
     * {@code MongoNotPrimaryException} — so retry with a fresh process each attempt, and fail
     * loudly rather than silently.
     */
    private void runInitializeProcess(final String uuid) throws InterruptedException, IOException {

        for (int attempt = 1; attempt <= INITIALIZE_ATTEMPTS; ++attempt) {

            final var initializeProcess = newInitializeProcess(uuid);
            if (initializeProcess == null) return;

            runProcess(initializeProcess);
            initializeProcess.waitFor();

            final int initializeProcessExit = initializeProcess.exitValue();

            if (initializeProcessExit == 0) {
                logger.info("Mongo Initializer process exited with code: 0");
                return;
            }

            logger.error("Mongo Initializer process exited with code: {} (attempt {}/{})",
                    initializeProcessExit, attempt, INITIALIZE_ATTEMPTS);

            if (attempt < INITIALIZE_ATTEMPTS) {
                sleep(CONNECT_POLLING_RATE);
                waitForConnect(port);
            }

        }

        throw new IllegalStateException(format(
                "Mongo Initializer failed after %d attempts; the replica set was never initiated.", INITIALIZE_ATTEMPTS));

    }

    private void runProcess(final Process process) {

        final var stdout = new Thread(log(process::getInputStream, m -> logger.info("mongod {}", m)));
        stdout.setDaemon(true);
        stdout.start();

        final var stderr = new Thread(log(process::getErrorStream, m -> logger.error("mongod {}", m)));
        stderr.setDaemon(true);
        stderr.start();

    }

    protected abstract Process newProcess(final String uuid) throws IOException;

    protected Process newInitializeProcess(final String uuid) throws IOException {
        return null;
    }

    @Override
    public void close() {
        kill(process, uuid);
    }

    protected abstract void kill(Process process, String uuid);

    /**
     * Waits until the instance answers the wire protocol on the published port. A raw socket
     * poll is not sufficient here: Docker's userland proxy accepts TCP connections on the
     * published port before mongod has bound its listener inside the container, so a
     * socket-only check races mongod's own boot and lets the initializer run against a server
     * that is not yet accepting connections (ECONNREFUSED inside the container). A
     * pre-initiation replica-set member answers {@code hello} with {@code isWritablePrimary: false}
     * — which is exactly the signal needed before {@code rs.initiate()} can run. TLS-backed
     * subclasses override {@link #newReadinessClient(int)} to speak TLS.
     */
    private void waitForConnect(final int port) throws InterruptedException {

        for (int i = 0; i < CONNECT_POLLING_CYCLES; ++i) {
            try (final var client = newReadinessClient(port)) {
                client.getDatabase("admin").runCommand(new BsonDocument("hello", new BsonInt32(1)));
                return;
            } catch (MongoException ex) {
                logger.debug("Mongo instance on port {} not yet answering hello.", port, ex);
            }
            sleep(CONNECT_POLLING_RATE);
        }

        throw new IllegalStateException(format(
                "Timed out waiting for Mongo instance on port %d to answer hello.", port));

    }

    /**
     * A short-lived client used only to poll readiness via the {@code hello} command. Overridden
     * by TLS-backed instances whose mongod refuses plaintext connections.
     */
    protected MongoClient newReadinessClient(final int port) {
        final var connectionString = format(
                "mongodb://127.0.0.1:%d/?connectTimeoutMS=1000&serverSelectionTimeoutMS=1000", port);
        return MongoClients.create(connectionString);
    }

    /**
     * A single-node replica set accepts the connection and returns from {@code rs.initiate()} well before it
     * finishes electing itself PRIMARY. Writing (e.g. Guice eager singletons in test bootstrap) before that
     * election completes fails with {@code MongoNotPrimaryException}, so poll {@code hello} until the server
     * reports itself writable. Uses the {@link #newReadinessClient(int)} hook so TLS-backed instances are
     * polled over TLS — a plaintext poll against a {@code --tlsMode requireTLS} mongod can never succeed,
     * which previously burned the full timeout on every SSL-instance start before continuing anyway.
     */
    private void waitForPrimary(final int port) throws InterruptedException {

        for (int i = 0; i < CONNECT_POLLING_CYCLES; ++i) {
            try (final var client = newReadinessClient(port)) {

                final var hello = client.getDatabase("admin")
                        .runCommand(new BsonDocument("hello", new BsonInt32(1)));

                final var writablePrimary = hello.containsKey("isWritablePrimary")
                        ? hello.get("isWritablePrimary")
                        : hello.get("ismaster");

                if (Boolean.TRUE.equals(writablePrimary)) {
                    return;
                }

            } catch (MongoException ex) {
                logger.debug("Mongo not yet ready for writes.", ex);
            }

            sleep(CONNECT_POLLING_RATE);
        }

        throw new IllegalStateException(format(
                "Timed out waiting for Mongo instance on port %d to become writable primary.", port));

    }

    public Runnable log(final Supplier<InputStream> inputStreamSupplier,
                        final Consumer<String> messageConsumer) {
        return () -> {
            try (var r = new InputStreamReader(inputStreamSupplier.get());
                 var br = new BufferedReader(r)) {

                var line = br.readLine();

                while (line != null) {
                    messageConsumer.accept(line);
                    line = br.readLine();
                }

            } catch (EOFException ex) {
                logger.info("Hit end of stream.");
            } catch (IOException ex) {
                logger.info("Caught IO Exception reading subprocess.", ex);
            }
        };
    }

}
