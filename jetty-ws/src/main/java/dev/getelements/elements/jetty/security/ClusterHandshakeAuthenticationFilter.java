package dev.getelements.elements.jetty.security;

import com.google.inject.Inject;
import dev.getelements.elements.sdk.service.auth.MachineTokenService;
import dev.getelements.elements.sdk.service.auth.SessionService;
import dev.getelements.elements.sdk.model.exception.UnauthorizedException;
import dev.getelements.elements.security.SessionSecretHeader;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Optional;

import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static dev.getelements.elements.sdk.model.Headers.BEARER;
import static dev.getelements.elements.sdk.model.Headers.WWW_AUTHENTICATE;

/**
 * Mandatory authentication for the cluster fabric's WebSocket handshake. The upgrade request must
 * carry one of:
 *
 * <ul>
 *     <li><strong>Session secret</strong> — the {@code Elements-SessionSecret} header (or a signed
 *     session token), validated through the standard {@link SessionService} chain; used by
 *     control-plane/system callers.</li>
 *     <li><strong>OIDC machine token</strong> — {@code Authorization: Bearer <token>}, verified via
 *     {@link MachineTokenService#verify(String, String)} (signature, expiry, issuer, audience) with
 *     revocation honored via its denylist; used by cloud/agent-issued automation.</li>
 * </ul>
 *
 * Requests carrying neither (or invalid credentials) are rejected with HTTP 401 before the
 * upgrade — the socket is never accepted unauthenticated.
 */
public class ClusterHandshakeAuthenticationFilter implements Filter {

    private static final Logger logger = LoggerFactory.getLogger(ClusterHandshakeAuthenticationFilter.class);

    /**
     * Audience the machine token must carry.
     */
    public static final String MACHINE_TOKEN_AUDIENCE =
            "dev.getelements.elements.cluster.auth.machine-token.audience";

    private MachineTokenService machineTokenService;

    private SessionService sessionService;

    private String machineTokenAudience;

    @Override
    public void init(final FilterConfig filterConfig) {}

    @Override
    public void doFilter(final ServletRequest _request, final ServletResponse _response, final FilterChain chain)
            throws IOException {

        final var request = (HttpServletRequest) _request;
        final var response = (HttpServletResponse) _response;

        try {

            final var bearerToken = bearerToken(request);

            if (bearerToken.isPresent()) {
                // Machine-token path: verify signature, expiry, issuer, audience, and revocation.
                getMachineTokenService().verify(bearerToken.get(), getMachineTokenAudience());
                chain.doFilter(request, response);
                return;
            }

            final var sessionSecret = SessionSecretHeader
                    .withValueSupplier(request::getHeader)
                    .getSessionSecret();

            if (sessionSecret.isPresent()) {
                // Session path: full standard validation (signed tokens verify locally; legacy
                // opaque secrets check-and-refresh) then proceed unscoped — the fabric's identity
                // is the peer's InstanceId, not the caller's user.
                getSessionService().checkAndRefreshSessionIfNecessary(sessionSecret.get());
                chain.doFilter(request, response);
                return;
            }

            reject(response, "Missing credentials.");

        } catch (UnauthorizedException ex) {
            reject(response, ex.getMessage());
        } catch (Exception ex) {
            logger.warn("Cluster handshake validation failed.", ex);
            reject(response, "Authentication failed.");
        }

    }

    private void reject(final HttpServletResponse response, final String message) throws IOException {
        response.setStatus(SC_UNAUTHORIZED);
        response.setHeader(WWW_AUTHENTICATE, BEARER);
        response.setContentType("application/json");
        response.getWriter().write(
                "{\"code\":\"UNAUTHORIZED\",\"message\":\"" + message.replace("\"", "'") + "\"}");
    }

    private Optional<String> bearerToken(final HttpServletRequest request) {
        final var authorization = request.getHeader(AUTHORIZATION_HEADER);
        if (authorization == null) return Optional.empty();
        final var trimmed = authorization.trim();
        if (!trimmed.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) return Optional.empty();
        final var token = trimmed.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    /**
     * The HTTP {@code Authorization} request header ({@code Headers.BEARER} is the
     * {@code WWW-Authenticate} scheme, not this header's name).
     */
    public static final String AUTHORIZATION_HEADER = "Authorization";

    private static final String BEARER_PREFIX = "Bearer ";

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
            @jakarta.inject.Named(MACHINE_TOKEN_AUDIENCE)
            final String machineTokenAudience) {
        this.machineTokenAudience = machineTokenAudience;
    }

}
