package dev.getelements.elements.sdk.mongo.test;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import dev.getelements.elements.sdk.model.exception.InternalException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;

import static java.lang.String.format;
import static java.nio.file.Files.setPosixFilePermissions;

public class SslCliMongoTestInstance extends CliMongoTestInstance {

    /**
     * The instance's server certificate is generated per run and self-signed; the readiness
     * poll only needs the wire protocol to answer over TLS, so it trusts anything. The actual
     * test clients perform full certificate validation through the elements TLS configuration.
     */
    private static final TrustManager[] INSECURE_TRUST = new TrustManager[] {
        new X509TrustManager() {
            @Override public void checkClientTrusted(final X509Certificate[] chain, final String authType) {}
            @Override public void checkServerTrusted(final X509Certificate[] chain, final String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }
    };

    public SslCliMongoTestInstance(final int port) {
        this(port, ELEMENTS_TESTED_VERSION);
    }

    public SslCliMongoTestInstance(final int port, final String version) {
        super(port, version);
    }

    @Override
    protected MongoClient newReadinessClient(final int port) {

        final SSLContext sslContext;
        try {
            sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, INSECURE_TRUST, null);
        } catch (final GeneralSecurityException ex) {
            throw new InternalException("Failed to build the TLS readiness context.", ex);
        }

        final var connectionString = new ConnectionString(format(
                "mongodb://127.0.0.1:%d/?connectTimeoutMS=1000&serverSelectionTimeoutMS=1000", port));

        final var settings = MongoClientSettings.builder()
                .applyConnectionString(connectionString)
                .applyToSslSettings(ssl -> ssl.enabled(true).context(sslContext))
                .build();

        return com.mongodb.client.MongoClients.create(settings);

    }

    @Override
    protected Process newProcess(final String uuid) throws IOException {

        final var certificates = new MongoTestSslCertificates();

        final var directory = certificates.getDirectory();
        final var permissions = PosixFilePermissions.fromString("rwxr-xr-x");
        setPosixFilePermissions(directory, permissions);

        return new ProcessBuilder()
                .command(
                        "docker",
                        "run",
                        "--name",
                        uuid,
                        "--rm",
                        "--volume",
                        format("%s:%s", certificates.getDirectory(), "/etc/mongod.conf.d"),
                        format("-p%d:27017", port),
                        format("mongo:%s", version)
                        ,
                        "--tlsMode",
                        "requireTLS",
                        "--tlsCertificateKeyFile",
                        "/etc/mongod.conf.d/server.pem"
                )
                .redirectErrorStream(true)
                .start();
    }

    @Override
    protected void kill(final Process process, final String uuid) {
        DockerMongoTestInstance.doKill(process, uuid);
    }

}
