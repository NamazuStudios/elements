package dev.getelements.elements.jetty.security;

import dev.getelements.elements.cluster.common.Constants;
import dev.getelements.elements.sdk.model.exception.UnauthorizedException;
import dev.getelements.elements.sdk.service.auth.MachineTokenService;
import dev.getelements.elements.sdk.service.auth.SessionService;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.function.Function;

/**
 * Validates the credentials on a cluster-fabric WebSocket handshake, per the Auth &amp; security
 * design's credential matrix:
 *
 * <ul>
 *     <li>{@code Authorization: Bearer <token>} — the OIDC machine-token path (cloud / agent-issued
 *     callers): signature, expiry, issuer, audience, and revocation via
 *     {@link MachineTokenService#verify(String, String)}.</li>
 *     <li>{@code Elements-SessionSecret: <minted session>} — the minted-session path
 *     (control-plane / system callers): full standard validation via
 *     {@link SessionService#checkAndRefreshSessionIfNecessary(String)}, proceeding unscoped since
 *     the fabric's identity is the peer's {@code InstanceId}, not the caller's user.</li>
 *     <li>Neither header present — rejected: the handshake is mandatory, never anonymous.</li>
 * </ul>
 *
 * <p>Transport-agnostic on purpose: the same validation serves the Jetty handler that gates the
 * upgrade (see {@link ClusterHandshakeAuthenticationHandler}) and any future enforcement point.
 * The credentials arrive as header values supplied by {@code headerSupplier}.</p>
 */
public class ClusterHandshakeAuthenticator {

    private static final Logger logger = LoggerFactory.getLogger(ClusterHandshakeAuthenticator.class);

    /**
     * Configuration key: the audience a presented machine token must carry. Bound by
     * {@code ElementsCoreModule.bindClusterAuthentication()}.
     */
    public static final String MACHINE_TOKEN_AUDIENCE =
            "dev.getelements.elements.cluster.auth.machine-token.audience";

    /**
     * The HTTP {@code Authorization} request header ({@code Headers.BEARER} is the
     * {@code WWW-Authenticate} scheme, not this header's name). Single-sourced with the wire
     * constants; the client side sends the same header name on the upgrade request.
     */
    public static final String AUTHORIZATION_HEADER = Constants.AUTHORIZATION_HEADER;

    private static final String BEARER_PREFIX = "Bearer ";

    private MachineTokenService machineTokenService;

    private SessionService sessionService;

    private String machineTokenAudience;

    /**
     * Validates the handshake credentials from the supplied header lookup, throwing
     * {@link UnauthorizedException} when the upgrade must be rejected.
     *
     * @param headerSupplier supplies the value of a named HTTP header, like
     *                       {@code jakarta.servlet.http.HttpServletRequest::getHeader} or
     *                       {@code org.eclipse.jetty.server.Request::getHeader}
     * @throws UnauthorizedException when credentials are missing or invalid
     */
    public void authenticate(final Function<String, String> headerSupplier) {

        final var bearerToken = bearerToken(headerSupplier);

        if (bearerToken.isPresent()) {
            // Machine-token path: verify signature, expiry, issuer, audience, and revocation.
            getMachineTokenService().verify(bearerToken.get(), getMachineTokenAudience());
            return;
        }

        final var sessionSecret = headerSupplier.apply(dev.getelements.elements.sdk.model.Headers.SESSION_SECRET);

        if (sessionSecret != null && !sessionSecret.isBlank()) {
            // Session path: full standard validation, then proceed unscoped.
            getSessionService().checkAndRefreshSessionIfNecessary(sessionSecret);
            return;
        }

        throw new UnauthorizedException("Missing credentials.");

    }

    private Optional<String> bearerToken(final Function<String, String> headerSupplier) {
        final var authorization = headerSupplier.apply(AUTHORIZATION_HEADER);
        if (authorization == null) return Optional.empty();
        final var trimmed = authorization.trim();
        if (!trimmed.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) return Optional.empty();
        final var token = trimmed.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    public MachineTokenService getMachineTokenService() {
        return machineTokenService;
    }

    @Inject
    public void setMachineTokenService(final MachineTokenService machineTokenService) {
        this.machineTokenService = machineTokenService;
    }

    public SessionService getSessionService() {
        return sessionService;
    }

    @Inject
    public void setSessionService(final SessionService sessionService) {
        this.sessionService = sessionService;
    }

    public String getMachineTokenAudience() {
        return machineTokenAudience;
    }

    @Inject
    public void setMachineTokenAudience(
            final @com.google.inject.name.Named(MACHINE_TOKEN_AUDIENCE) String machineTokenAudience) {
        this.machineTokenAudience = machineTokenAudience;
    }

    /**
     * The sink for unexpected validation failures; kept for symmetric logging with the old filter.
     */
    static void logUnexpectedFailure(final Exception ex) {
        logger.warn("Cluster handshake validation failed.", ex);
    }

}
