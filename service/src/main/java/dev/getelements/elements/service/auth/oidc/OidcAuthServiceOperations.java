package dev.getelements.elements.service.auth.oidc;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTDecodeException;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.dao.ApplicationDao;
import dev.getelements.elements.sdk.dao.OidcAuthSchemeDao;
import dev.getelements.elements.sdk.dao.ProfileDao;
import dev.getelements.elements.sdk.service.auth.SessionTokenIssuer;
import dev.getelements.elements.sdk.model.auth.OidcAuthLoginEvent;
import dev.getelements.elements.sdk.model.auth.OidcAuthScheme;
import dev.getelements.elements.sdk.model.auth.OidcProviderConfiguration;
import dev.getelements.elements.sdk.model.exception.ForbiddenException;
import dev.getelements.elements.sdk.model.exception.InternalException;
import dev.getelements.elements.sdk.model.exception.InvalidDataException;
import dev.getelements.elements.sdk.model.auth.JWK;
import dev.getelements.elements.sdk.model.auth.JWKSet;
import dev.getelements.elements.sdk.model.application.Application;
import dev.getelements.elements.sdk.model.auth.OidcAuthScheme;
import dev.getelements.elements.sdk.model.auth.OidcClaim;
import dev.getelements.elements.sdk.model.profile.Profile;
import dev.getelements.elements.sdk.model.session.OidcSessionRequest;
import dev.getelements.elements.sdk.model.session.Session;
import dev.getelements.elements.sdk.model.session.SessionCreation;
import dev.getelements.elements.sdk.model.user.User;
import dev.getelements.elements.sdk.service.name.NameService;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.ws.rs.client.Client;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static dev.getelements.elements.sdk.service.Constants.OIDC_JWKS_REFRESH_SECONDS;
import static dev.getelements.elements.sdk.service.auth.OidcAuthService.OIDC_AUTH_LOGIN_EVENT;
import static dev.getelements.elements.sdk.service.Constants.SESSION_TIMEOUT_SECONDS;
import static java.lang.System.currentTimeMillis;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

public class OidcAuthServiceOperations {

    private static final Logger logger = LoggerFactory.getLogger(OidcAuthServiceOperations.class);

    private static final String RSA_KTY = "RSA";

    private static final String EC_KTY = "EC";

    private Client client;

    private NameService nameService;

    private ProfileDao profileDao;

    private SessionTokenIssuer sessionTokenIssuer;

    private ApplicationDao applicationDao;

    private OidcAuthSchemeDao oidcAuthSchemeDao;

    private ElementRegistry elementRegistry;

    private long sessionTimeoutSeconds;

    private long jwksRefreshIntervalSeconds;


    public SessionCreation createOrUpdateUserWithToken(
            final OidcSessionRequest oidcSessionRequest,
            final BiFunction<DecodedJWT, OidcAuthScheme, User> userMapper) {

        final DecodedJWT decodedJWT;
        final var identityToken = oidcSessionRequest.getJwt();

        try {
            decodedJWT = JWT.decode(identityToken);
        } catch (JWTDecodeException ex) {
            throw new InvalidDataException(ex.getMessage(), ex);
        }

        final var schemeId = decodedJWT.getClaim(OidcAuthServiceOperations.Claim.SCHEME.value).asString();
        final var schemeSearch = getOidcAuthSchemeDao().findAuthScheme(schemeId);

        if(schemeSearch.isEmpty()) {
            throw new ForbiddenException("No scheme with issuer " + schemeId + " was found");
        }

        final var scheme = schemeSearch.get();

        // Attempts to validate the identity, and if it is not valid presumes that the request should be forbidden.
        // No expected audience/nonce here: this is the direct-id_token path, which has no attempt-bound nonce,
        // and today's schemes carry no client id to check the audience against.
        verify(decodedJWT, scheme, null, null);

        return buildSession(decodedJWT, scheme, userMapper, oidcSessionRequest.getApplicationNameOrId(), null);
    }

    /**
     * Decodes and validates a possessed id_token against the given scheme, additionally checking the audience
     * (if {@code expectedAudience} is non-null) and nonce (if {@code expectedNonce} is non-null) claims. Shared by
     * the direct id_token path ({@link #createOrUpdateUserWithToken}, which passes both as {@code null}) and the
     * browser-redirect callback path, which passes the provider's client id and the attempt's bound nonce.
     *
     * @param idToken the id_token to decode and validate
     * @param scheme the scheme to validate against
     * @param expectedAudience the expected 'aud' claim value, or {@code null} to skip the check
     * @param expectedNonce the expected 'nonce' claim value, or {@code null} to skip the check
     * @return the decoded, validated JWT
     */
    public DecodedJWT decodeAndVerify(final String idToken,
                                       final OidcAuthScheme scheme,
                                       final String expectedAudience,
                                       final String expectedNonce) {

        final DecodedJWT decodedJWT;

        try {
            decodedJWT = JWT.decode(idToken);
        } catch (JWTDecodeException ex) {
            throw new InvalidDataException(ex.getMessage(), ex);
        }

        verify(decodedJWT, scheme, expectedAudience, expectedNonce);
        return decodedJWT;

    }

    /**
     * Maps and creates/updates the user and session for an already-validated JWT. Callers that have already
     * validated the token (e.g. via {@link #decodeAndVerify}) use this directly rather than re-validating through
     * {@link #createOrUpdateUserWithToken}.
     *
     * @param decodedJWT the already-validated, decoded JWT
     * @param scheme the scheme the token was validated against
     * @param userMapper resolves/creates the {@link User} for the token
     * @return the created session
     */
    public SessionCreation createOrUpdateUserWithVerifiedToken(
            final DecodedJWT decodedJWT,
            final OidcAuthScheme scheme,
            final BiFunction<DecodedJWT, OidcAuthScheme, User> userMapper) {
        return createOrUpdateUserWithVerifiedToken(decodedJWT, scheme, userMapper, null);
    }

    /**
     * Same as {@link #createOrUpdateUserWithVerifiedToken(DecodedJWT, OidcAuthScheme, BiFunction)}, additionally
     * requesting that the given application's primary profile be attached to the resulting session (gated
     * auto-create), exactly as {@link #createOrUpdateUserWithToken} does via
     * {@link OidcSessionRequest#getApplicationNameOrId()}.
     *
     * @param requestedApplicationNameOrId the application name/ID to attach, or {@code null} for the legacy
     *                                      JWT aud-claim-driven, ungated behavior
     */
    public SessionCreation createOrUpdateUserWithVerifiedToken(
            final DecodedJWT decodedJWT,
            final OidcAuthScheme scheme,
            final BiFunction<DecodedJWT, OidcAuthScheme, User> userMapper,
            final String requestedApplicationNameOrId) {
        return createOrUpdateUserWithVerifiedToken(decodedJWT, scheme, userMapper, requestedApplicationNameOrId, null);
    }

    /**
     * Same as {@link #createOrUpdateUserWithVerifiedToken(DecodedJWT, OidcAuthScheme, BiFunction, String)},
     * additionally carrying the resolved {@link OidcProviderConfiguration} into the published login event.
     *
     * @param decodedJWT the already-validated, decoded JWT
     * @param scheme the scheme the token was validated against
     * @param userMapper resolves/creates the {@link User} for the token
     * @param requestedApplicationNameOrId the application name/ID to attach, or {@code null} for the legacy
     *                                      JWT aud-claim-driven, ungated behavior
     * @param provider the provider configuration the login went through, or {@code null} if none applies
     * @return the created session
     */
    public SessionCreation createOrUpdateUserWithVerifiedToken(
            final DecodedJWT decodedJWT,
            final OidcAuthScheme scheme,
            final BiFunction<DecodedJWT, OidcAuthScheme, User> userMapper,
            final String requestedApplicationNameOrId,
            final OidcProviderConfiguration provider) {
        return buildSession(decodedJWT, scheme, userMapper, requestedApplicationNameOrId, provider);
    }

    /**
     * Same as {@link #createSessionForResolvedUser(User)}, additionally requesting that the given application's
     * primary profile be attached to the resulting session, exactly as {@link #buildSession} does for a live
     * token — reusing an existing primary profile if one is already present, otherwise gated auto-create
     * (subject to the application's autoCreateProfile/maxProfiles settings) if {@code explicitlyRequested}, or
     * the legacy, ungated get-or-create behavior otherwise. Used by the login-attempt confirm flow, where the
     * user was resolved (and any account-link mutation already performed) from claims persisted by an earlier
     * callback — including the application id/name resolved at that time from the request or the token's own
     * {@code aud} claim — not a live JWT.
     *
     * @param user the already-resolved user
     * @param applicationNameOrId the application name/ID to attach, or {@code null} for none
     * @param explicitlyRequested whether {@code applicationNameOrId} came from an explicit request value (gated
     *                            auto-create) as opposed to the token's {@code aud} claim (legacy, ungated)
     * @return the created session
     */
    public SessionCreation createSessionForResolvedUser(final User user,
                                                          final String applicationNameOrId,
                                                          final boolean explicitlyRequested) {
        return createSessionForResolvedUser(user, applicationNameOrId, explicitlyRequested, null);
    }

    /**
     * Same as {@link #createSessionForResolvedUser(User, String, boolean)}, additionally carrying the
     * resolved {@link OidcProviderConfiguration} into the published login event.
     *
     * @param user the already-resolved user
     * @param applicationNameOrId the application name/ID to attach, or {@code null} for none
     * @param explicitlyRequested whether {@code applicationNameOrId} came from an explicit request value
     * @param provider the provider configuration the login went through, or {@code null} if none applies
     * @return the created session
     */
    public SessionCreation createSessionForResolvedUser(final User user,
                                                          final String applicationNameOrId,
                                                          final boolean explicitlyRequested,
                                                          final OidcProviderConfiguration provider) {
        final long expiry = MILLISECONDS.convert(getSessionTimeoutSeconds(), SECONDS) + currentTimeMillis();
        final var session = new Session();
        session.setUser(user);
        session.setExpiry(expiry);
        attachApplicationProfile(session, user, applicationNameOrId, explicitlyRequested);
        final var sessionCreation = getSessionTokenIssuer().issue(session);
        publishLoginEvent(session, null, null, provider);
        return sessionCreation;
    }

    /**
     * Builds and persists a session for an already-resolved user, with no token of its own to run through
     * {@link #buildSession}. Used by the login-attempt confirm flow, where the user was resolved (and any
     * account-link mutation already performed) from claims persisted by an earlier callback, not a live JWT.
     *
     * @param user the already-resolved user
     * @return the created session
     */
    public SessionCreation createSessionForResolvedUser(final User user) {
        return createSessionForResolvedUser(user, null, false);
    }

    private SessionCreation buildSession(final DecodedJWT decodedJWT,
                                          final OidcAuthScheme scheme,
                                          final BiFunction<DecodedJWT, OidcAuthScheme, User> userMapper,
                                          final String requestedApplicationNameOrId,
                                          final OidcProviderConfiguration provider) {

        // Maps the user, writing it to the database.
        final User user = userMapper.apply(decodedJWT, scheme);
        final long expiry = MILLISECONDS.convert(getSessionTimeoutSeconds(), SECONDS) + currentTimeMillis();
        final var session = new Session();

        // The request-supplied application takes precedence over the JWT's own aud claim. It lets a caller
        // explicitly opt into a gated auto-create (subject to autoCreateProfile/maxProfiles); the aud claim
        // alone preserves the legacy, deliberately ungated get-or-create behavior.
        final var applicationId = requestedApplicationNameOrId != null
                ? requestedApplicationNameOrId
                : decodedJWT.getClaim(OidcAuthServiceOperations.Claim.APPLICATION_ID.value).asString();

        session.setUser(user);
        session.setExpiry(expiry);

        attachApplicationProfile(session, user, applicationId, requestedApplicationNameOrId != null);

        final var sessionCreation = getSessionTokenIssuer().issue(session);
        publishLoginEvent(session, decodedJWT.getToken(), scheme, provider);
        return sessionCreation;
    }

    /**
     * Publishes {@code OIDC_AUTH_LOGIN_EVENT} for a successful authentication. The payload is a single
     * {@link OidcAuthLoginEvent} (event arguments must be non-null), whose individual fields may be null
     * when the flow cannot know them.
     *
     * @param session the issued session, carrying the user and the attached profile (if any)
     * @param idToken the raw validated id_token, or {@code null} if the flow has no live token
     * @param scheme the scheme the token was validated against, or {@code null} if unavailable
     * @param provider the provider configuration used, or {@code null} if unavailable
     */
    private void publishLoginEvent(final Session session,
                                   final String idToken,
                                   final OidcAuthScheme scheme,
                                   final OidcProviderConfiguration provider) {
        getElementRegistry().publish(Event.builder()
                .argument(new OidcAuthLoginEvent(
                        session.getUser(), session.getProfile(), idToken, scheme, provider))
                .named(OIDC_AUTH_LOGIN_EVENT)
                .build());
    }

    /**
     * Resolves the application to attach and, if found, attaches its existing primary profile for {@code user}
     * if one is already present — otherwise gated auto-create (subject to autoCreateProfile/maxProfiles) if
     * {@code gatedAutoCreate}, or the legacy, ungated get-or-create behavior otherwise. Shared by
     * {@link #buildSession} (live token, {@code gatedAutoCreate} true iff the caller explicitly requested an
     * application) and {@link #createSessionForResolvedUser(User, String, boolean)} (account-linking confirm,
     * resolved earlier from either the request or the token's own {@code aud} claim).
     */
    private void attachApplicationProfile(final Session session,
                                           final User user,
                                           final String applicationId,
                                           final boolean gatedAutoCreate) {

        if (applicationId == null) {
            return;
        }

        final var applicationOptional = getApplicationDao().findActiveApplication(applicationId);

        if (applicationOptional.isEmpty()) {
            return;
        }

        final var application = applicationOptional.get();
        final var existingProfile = getProfileDao().findPrimaryProfile(user.getId(), application.getId());

        final Profile profile = existingProfile.isPresent()
                ? existingProfile.get()
                : gatedAutoCreate
                        ? autoCreatePrimaryProfileIfConfigured(user, application)
                        : getProfileDao().createOrRefreshProfile(map(user, application));

        if (profile != null) {
            session.setProfile(profile);
            session.setApplication(application);
        }

    }

    private Profile autoCreatePrimaryProfileIfConfigured(final User user, final Application application) {

        final var maxProfiles = application.getMaxProfiles();

        if (!Boolean.TRUE.equals(application.getAutoCreateProfile()) || maxProfiles == null || maxProfiles < 1) {
            return null;
        }

        return getProfileDao().createSlottedProfile(map(user, application), Map.of());

    }

    private void verify(final DecodedJWT jwt,
                         final OidcAuthScheme scheme,
                         final String expectedAudience,
                         final String expectedNonce) {

        if (scheme.getIssuer() != null && !scheme.getIssuer().equals(jwt.getIssuer())) {
            throw new ForbiddenException("Issuer mismatch");
        }

        if (expectedAudience != null) {
            final var audience = jwt.getAudience();
            if (audience == null || !audience.contains(expectedAudience)) {
                throw new ForbiddenException("Audience mismatch");
            }
        }

        if (expectedNonce != null) {
            final var nonce = jwt.getClaim("nonce").asString();
            if (!expectedNonce.equals(nonce)) {
                throw new ForbiddenException("Nonce mismatch");
            }
        }

        final var kid = jwt.getHeaderClaim(OidcClaim.KID.getValue()).asString();

        // A scheme with no keys fetched yet (or a legacy record predating the keys field) has null here rather
        // than an empty list; treated the same as "no matching key" so it falls through to the fetch-on-miss path.
        final var jwk = (scheme.getKeys() == null ? List.<JWK>of() : scheme.getKeys())
                .stream()
                .filter(k -> Objects.equals(k.getKid(), kid))
                .findFirst()
                .orElse(null);

        //Staleness only forces a refresh when there's a keysUrl to refresh from; a scheme with no keysUrl has
        //no other source of truth, so its keys are always trusted as-is.
        if(jwk != null && !(scheme.getKeysUrl() != null && isKeysStale(scheme))) {
            final var algorithm = getAlgorithmFromJWK(jwk);
            if (attemptVerify(jwt, algorithm) == null) {
                throw new ForbiddenException("Signature verification failed");
            }
            return;
        }

        //If we don't have a matching, fresh JWK for the provided KID, attempt to fetch
        if(scheme.getKeysUrl() != null) {
            fetchPublicKeys(kid, scheme)
                .map(algorithm -> attemptVerify(jwt, algorithm))
                .filter(Objects::nonNull)
                .findFirst()
                .orElseThrow(() -> new ForbiddenException("No matching JWK for the provided key id"));
            return;
        }

        throw new ForbiddenException("No matching JWK for the provided key id");
    }

    private boolean isKeysStale(final OidcAuthScheme scheme) {
        final var keysFetchedAt = scheme.getKeysFetchedAt();
        if (keysFetchedAt == null) return true;
        final var now = currentTimeMillis() / 1000;
        return now - keysFetchedAt > getJwksRefreshIntervalSeconds();
    }

    private DecodedJWT attemptVerify(final DecodedJWT jwt,
                                     final Algorithm algorithm) {
        try {

            //Check the signature
            algorithm.verify(jwt);

            //Check the expiry
            final var exp = jwt.getClaim("exp").asLong();
            final var now = currentTimeMillis() / 1000;

            if(exp < now) {
                throw new ForbiddenException("Token has expired");
            }

            return jwt;

        } catch (JWTVerificationException ex) {
            logger.trace("Key verification failed for {}", algorithm, ex);
            return null;
        }

    }

    private Stream<Algorithm> fetchPublicKeys(String kid, OidcAuthScheme scheme) {

        final JWKSet jwkSet = getClient()
                .target(scheme.getKeysUrl())
                .request(scheme.getMediaType())
                .get(JWKSet.class);

        if (jwkSet.getKeys() == null) throw new InternalException("Error fetching JWKs at " + scheme.getKeysUrl());

        //Update scheme with new keys
        scheme.setKeys(jwkSet.getKeys());
        scheme.setKeysFetchedAt(currentTimeMillis() / 1000);
        getOidcAuthSchemeDao().updateAuthScheme(scheme);

        return jwkSet.getKeys()
                .stream()
                .map(this::getAlgorithmFromJWK);
    }

    private Algorithm getAlgorithmFromJWK(final JWK k) {

        final PublicKey publicKey;

        try {
            if (RSA_KTY.equalsIgnoreCase(k.getKty())) {
                publicKey = new RSAKey.Builder(Base64URL.from(k.getN()), Base64URL.from(k.getE()))
                        .build()
                        .toRSAPublicKey();
            } else if (EC_KTY.equalsIgnoreCase(k.getKty())) {
                final var curve = Curve.parse(k.getCrv());
                publicKey = new ECKey.Builder(curve, Base64URL.from(k.getX()), Base64URL.from(k.getY()))
                        .build()
                        .toECPublicKey();
            } else {
                throw new InternalException("Unsupported JWK key type: " + k.getKty());
            }
        } catch (JOSEException ex) {
            throw new InternalException(ex);
        }

        return algorithmFor(k.getAlg(), publicKey);

    }

    private Algorithm algorithmFor(final String alg, final PublicKey publicKey) {
        if (alg == null) {
            throw new InternalException("JWK is missing its 'alg' property");
        }

        return switch (alg) {
            case "RS256" -> Algorithm.RSA256((RSAPublicKey) publicKey, null);
            case "RS384" -> Algorithm.RSA384((RSAPublicKey) publicKey, null);
            case "RS512" -> Algorithm.RSA512((RSAPublicKey) publicKey, null);
            case "ES256" -> Algorithm.ECDSA256((ECPublicKey) publicKey, null);
            case "ES384" -> Algorithm.ECDSA384((ECPublicKey) publicKey, null);
            case "ES512" -> Algorithm.ECDSA512((ECPublicKey) publicKey, null);
            default -> throw new InternalException("Unsupported JWK alg: " + alg);
        };
    }

    private Profile map(final User user,
                        final Application application) {

        final var profile = new Profile();
        profile.setUser(user);
        profile.setDisplayName(getNameService().generateQualifiedName());
        profile.setApplication(application);

        return profile;
    }

    public Client getClient() {
        return client;
    }

    public ElementRegistry getElementRegistry() {
        return elementRegistry;
    }

    @Inject
    public void setElementRegistry(ElementRegistry elementRegistry) {
        this.elementRegistry = elementRegistry;
    }

    @Inject
    public void setClient(Client client) {
        this.client = client;
    }

    public NameService getNameService() {
        return nameService;
    }

    @Inject
    public void setNameService(NameService nameService) {
        this.nameService = nameService;
    }

    public ProfileDao getProfileDao() {
        return profileDao;
    }

    @Inject
    public void setProfileDao(ProfileDao profileDao) {
        this.profileDao = profileDao;
    }

    public SessionTokenIssuer getSessionTokenIssuer() {
        return sessionTokenIssuer;
    }

    @Inject
    public void setSessionTokenIssuer(SessionTokenIssuer sessionTokenIssuer) {
        this.sessionTokenIssuer = sessionTokenIssuer;
    }

    public ApplicationDao getApplicationDao() {
        return applicationDao;
    }

    @Inject
    public void setApplicationDao(ApplicationDao applicationDao) {
        this.applicationDao = applicationDao;
    }

    public long getSessionTimeoutSeconds() {
        return sessionTimeoutSeconds;
    }

    @Inject
    public void setSessionTimeoutSeconds(@Named(SESSION_TIMEOUT_SECONDS) long sessionTimeoutSeconds) {
        this.sessionTimeoutSeconds = sessionTimeoutSeconds;
    }

    public OidcAuthSchemeDao getOidcAuthSchemeDao() {
        return oidcAuthSchemeDao;
    }

    @Inject
    public void setOidcAuthSchemeDao(OidcAuthSchemeDao oidcAuthSchemeDao) {
        this.oidcAuthSchemeDao = oidcAuthSchemeDao;
    }

    public long getJwksRefreshIntervalSeconds() {
        return jwksRefreshIntervalSeconds;
    }

    @Inject
    public void setJwksRefreshIntervalSeconds(@Named(OIDC_JWKS_REFRESH_SECONDS) long jwksRefreshIntervalSeconds) {
        this.jwksRefreshIntervalSeconds = jwksRefreshIntervalSeconds;
    }

    /**
     * The standard OIDC {@code profile} scope claim names (OpenID Connect Core 1.0 §5.1), excluding {@code sub}/
     * {@code email}/{@code email_verified} (handled separately, with dedicated user-uid linking) and
     * token/session metadata such as {@code aud}/{@code iss}/{@code exp}/{@code iat}/{@code nonce} (not profile
     * data, and mostly change on every login).
     */
    static final List<String> PROFILE_CLAIM_NAMES = List.of(
            "name", "given_name", "family_name", "middle_name", "nickname", "preferred_username",
            "profile", "picture", "website", "gender", "birthdate", "zoneinfo", "locale", "updated_at"
    );

    /**
     * Reads a claim as a string, tolerating a bare {@code null} from {@link DecodedJWT#getClaim(String)} — a real
     * {@code DecodedJWT} never returns null there (a missing claim comes back as a {@code NullClaim} whose
     * {@code asString()} is null), but a mocked one used in tests can return a bare null for an unstubbed claim
     * name. All claim reads in this package should go through this rather than calling {@code getClaim(...)
     * .asString()} directly.
     *
     * @param jwt the decoded id_token
     * @param claimName the claim name
     * @return the claim's string value, or {@code null} if absent
     */
    public static String claimAsString(final DecodedJWT jwt, final String claimName) {
        final var claim = jwt.getClaim(claimName);
        return claim == null ? null : claim.asString();
    }

    /**
     * Extracts whichever standard OIDC profile-scope claims are actually present in the given token, keyed by
     * their raw claim name. Used to snapshot a linked scheme's reported profile data onto {@link User#getLinkedAccountProfiles()}.
     *
     * @param jwt the decoded id_token
     * @return a map of present profile claim names to their string values; empty if none are present
     */
    public static Map<String, String> extractProfileClaims(final DecodedJWT jwt) {

        final var claims = new HashMap<String, String>();

        for (final var claimName : PROFILE_CLAIM_NAMES) {
            final var value = claimAsString(jwt, claimName);
            if (value != null && !value.isEmpty()) {
                claims.put(claimName, value);
            }
        }

        return claims;

    }

    /**
     * Merges userinfo-claims into an id_token-claims snapshot: the id_token is the signed, verified artifact, so
     * its claims always win; userinfo (fetched with the short-lived access token, per OIDC Core §5.3) only fills
     * names the token does not carry. Used by the authorization-code callback to capture userinfo-only claims —
     * e.g. Twitch serves {@code picture} exclusively through userinfo (issue #263).
     *
     * @param idTokenClaims the profile claims extracted from the verified id_token
     * @param userinfoClaims the profile claims fetched from the provider's userinfo endpoint, or empty
     * @return a new map: id_token claims, with userinfo filling the gaps
     */
    public static Map<String, String> mergeProfileClaims(final Map<String, String> idTokenClaims,
                                                          final Map<String, String> userinfoClaims) {

        if (userinfoClaims == null || userinfoClaims.isEmpty()) {
            return idTokenClaims;
        }

        final var merged = new HashMap<String, String>(idTokenClaims);
        for (final var entry : userinfoClaims.entrySet()) {
            final var name = entry.getKey();
            if (!merged.containsKey(name) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                merged.put(name, entry.getValue());
            }
        }

        return merged;

    }

    public enum Claim {

        EMAIL("email"),

        PREFERRED_USERNAME("preferred_username"),

        GIVEN_NAME("given_name"),

        FAMILY_NAME("family_name"),

        USER_ID(OidcClaim.SUB.getValue()),

        SCHEME(OidcClaim.ISS.getValue()),
        APPLICATION_ID(OidcClaim.AUD.getValue());

        public final String value;

        Claim(final String value) {
            this.value = value;
        }

    }

}
