package dev.getelements.elements.service.auth.oidc;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The subset of an OIDC/OAuth2 token endpoint response needed by the browser-redirect login flow. Internal
 * wire-format DTO only. {@code refresh_token} is intentionally not modeled — provider tokens are never stored
 * or returned to the client. {@code access_token} is modeled <em>transiently</em>: it lives only for the duration
 * of the callback's userinfo fetch (issue #263 — userinfo-only claims like Twitch's {@code picture} need it) and
 * is discarded with this object before the callback returns; it is never persisted, logged, or returned to any
 * client.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class OidcTokenResponse {

    @JsonProperty("id_token")
    private String idToken;

    @JsonProperty("access_token")
    private String accessToken;

    public String getIdToken() {
        return idToken;
    }

    public void setIdToken(String idToken) {
        this.idToken = idToken;
    }

    public String getAccessToken() {
        return accessToken;
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

}
