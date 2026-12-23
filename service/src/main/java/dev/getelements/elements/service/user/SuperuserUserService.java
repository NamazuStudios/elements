package dev.getelements.elements.service.user;

import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.Event;
import dev.getelements.elements.sdk.dao.SessionDao;
import dev.getelements.elements.sdk.dao.UserDao;
import dev.getelements.elements.sdk.model.Pagination;
import dev.getelements.elements.sdk.model.profile.Profile;
import dev.getelements.elements.sdk.model.session.Session;
import dev.getelements.elements.sdk.model.session.SessionCreation;
import dev.getelements.elements.sdk.model.user.*;
import dev.getelements.elements.sdk.model.exception.InvalidDataException;
import dev.getelements.elements.sdk.model.security.PasswordGenerator;
import dev.getelements.elements.sdk.service.auth.SessionTokenIssuer;
import dev.getelements.elements.sdk.service.name.NameService;
import dev.getelements.elements.sdk.service.user.UserService;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import dev.getelements.elements.sdk.model.util.MapperRegistry;

import java.util.ArrayList;

import static dev.getelements.elements.sdk.service.user.UserService.*;

import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.common.base.Strings.nullToEmpty;
import static dev.getelements.elements.sdk.service.Constants.SESSION_TIMEOUT_SECONDS;
import static dev.getelements.elements.sdk.service.Constants.UNSCOPED;
import static dev.getelements.elements.util.PhoneNormalizer.normalizePhoneNb;
import static java.lang.System.currentTimeMillis;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 *
 *
 * Created by patricktwohig on 3/26/15.
 */
public class SuperuserUserService extends AbstractUserService implements UserService {

    private MapperRegistry mapperRegistry;

    private UserDao userDao;

    private SessionDao sessionDao;

    private NameService nameService;

    private SessionTokenIssuer sessionTokenIssuer;

    private PasswordGenerator passwordGenerator;

    private PasswordPolicyValidator passwordPolicyValidator;

    private long sessionTimeoutSeconds;

    @Override
    public User getUser(String userId) {
        return getUserDao().findUser(userId).orElse(null);
    }

    @Override
    public Pagination<User> getUsers(int offset, int count) {
        return getUserDao().getUsers(offset, count);
    }

    @Override
    public Pagination<User> getUsers(int offset, int count, String search) {
        return getUserDao().getUsers(offset, count, search);
    }

    @Override
    public UserCreateResponse createUser(final UserCreateRequest userCreateRequest) {

        final var user = new User();

        //TODO: check is mapper or dozzer mapper would solve setting values issue
        user.setEmail(userCreateRequest.getEmail());
        user.setName(userCreateRequest.getName());
        user.setLevel(userCreateRequest.getLevel());
        user.setPrimaryPhoneNb(normalizePhoneNb(userCreateRequest.getPrimaryPhoneNb()).orElse(null));
        user.setFirstName(userCreateRequest.getFirstName());
        user.setLastName(userCreateRequest.getLastName());

        getNameService().assignNameAndEmailIfNecessary(user);

        // reuse existing DAO method
        final String password;

        if (isNullOrEmpty(userCreateRequest.getPassword())) {
            password = getPasswordGenerator().generate();
        } else {
            getPasswordPolicyValidator().validate(userCreateRequest.getPassword());
            password = userCreateRequest.getPassword();
        }

        final var created = getUserDao().createUserWithPasswordStrict(user, password);

        getElementRegistry().publish(Event.builder()
                .argument(created)
                .named(USER_CREATED_EVENT)
                .build());

        final var response = getMapper().map(created, UserCreateResponse.class);
        response.setPassword(password);

        final var profiles = userCreateRequest.getProfiles();

        final var createdProfiles = profiles == null
                ? new ArrayList<Profile>()
                : new ArrayList<>(createProfiles(created.getId(), profiles));

        final var autoCreatedProfile = autoCreateExplicitProfileIfRequested(created.getId(), userCreateRequest);

        if (autoCreatedProfile != null) {
            createdProfiles.add(autoCreatedProfile);
        }

        response.setProfiles(createdProfiles);

        return response;

    }

    @Override
    public User updateUser(final String userId, final UserUpdateRequest userUpdateRequest) {

        final var user = new User();

        user.setId(userId);
        user.setEmail(userUpdateRequest.getEmail());
        user.setName(userUpdateRequest.getName());
        user.setLevel(userUpdateRequest.getLevel());
        user.setPrimaryPhoneNb(normalizePhoneNb(userUpdateRequest.getPrimaryPhoneNb()).orElse(null));
        user.setFirstName(userUpdateRequest.getFirstName());
        user.setLastName(userUpdateRequest.getLastName());

        final String password = nullToEmpty(userUpdateRequest.getPassword()).trim();

        final User updated;

        if (isNullOrEmpty(password)) {
            updated = getUserDao().updateUser(user);
        } else {
            getPasswordPolicyValidator().validate(password);
            updated = getUserDao().updateUser(user, password);
        }

        getElementRegistry().publish(Event.builder()
                .argument(updated)
                .named(USER_UPDATED_EVENT)
                .build());

        return updated;

    }

    @Override
    public SessionCreation updateUserPassword(
            final String userId,
            final UserUpdatePasswordRequest userUpdatePasswordRequest) {

        // Self-service password change: the admin dashboard is superuser-only, so this is the path the
        // change-password card actually hits. Changing another user's password goes through
        // updateUser(user, password), which needs no old-password verification.

        checkForCurrentUser(userId);

        final var user = getUserDao().getUser(userId);
        final var oldPassword = nullToEmpty(userUpdatePasswordRequest.getOldPassword()).trim();
        final var newPassword = nullToEmpty(userUpdatePasswordRequest.getNewPassword()).trim();

        getPasswordPolicyValidator().validate(newPassword);

        // The DAO update matches on the old password and throws NotFound when it doesn't, so a wrong
        // old password fails before anything is revoked.

        getUserDao().updateUser(user, newPassword, oldPassword);

        // Rotate credentials for every outstanding session -- including the caller's other signed
        // session tokens -- then issue the fresh one LAST so it survives the revocation. The dashboard
        // adopts the returned secret, keeping the caller signed in under the rotated credential.

        getSessionDao().deleteSessionsForUser(userId);

        final long expiry = MILLISECONDS.convert(getSessionTimeoutSeconds(), SECONDS) + currentTimeMillis();

        final var session = new Session();
        session.setExpiry(expiry);
        session.setUser(user);

        getElementRegistry().publish(Event.builder()
                .argument(user)
                .named(USER_UPDATED_EVENT)
                .build());

        return getSessionTokenIssuer().issue(session);

    }

    @Override
    public void deleteUser(String userId) {
        final var user = getUserDao().getUser(userId);
        getUserDao().softDeleteUser(userId);
        getElementRegistry().publish(Event.builder()
                .argument(user)
                .named(USER_DELETED_EVENT)
                .build());
    }

    public MapperRegistry getMapper() {
        return mapperRegistry;
    }

    @Inject
    public void setMapper(MapperRegistry mapperRegistry) {
        this.mapperRegistry = mapperRegistry;
    }

    public UserDao getUserDao() {
        return userDao;
    }

    @Inject
    public void setUserDao(UserDao userDao) {
        this.userDao = userDao;
    }

    public SessionDao getSessionDao() {
        return sessionDao;
    }

    @Inject
    public void setSessionDao(SessionDao sessionDao) {
        this.sessionDao = sessionDao;
    }

    public NameService getNameService() {
        return nameService;
    }

    @Inject
    public void setNameService(@Named(UNSCOPED) NameService nameService) {
        this.nameService = nameService;
    }

    public SessionTokenIssuer getSessionTokenIssuer() {
        return sessionTokenIssuer;
    }

    @Inject
    public void setSessionTokenIssuer(SessionTokenIssuer sessionTokenIssuer) {
        this.sessionTokenIssuer = sessionTokenIssuer;
    }

    public PasswordGenerator getPasswordGenerator() {
        return passwordGenerator;
    }

    @Inject
    public void setPasswordGenerator(PasswordGenerator passwordGenerator) {
        this.passwordGenerator = passwordGenerator;
    }

    public long getSessionTimeoutSeconds() {
        return sessionTimeoutSeconds;
    }

    @Inject
    public void setSessionTimeoutSeconds(@Named(SESSION_TIMEOUT_SECONDS) long sessionTimeoutSeconds) {
        this.sessionTimeoutSeconds = sessionTimeoutSeconds;
    }

    public PasswordPolicyValidator getPasswordPolicyValidator() {
        return passwordPolicyValidator;
    }

    @Inject
    public void setPasswordPolicyValidator(PasswordPolicyValidator passwordPolicyValidator) {
        this.passwordPolicyValidator = passwordPolicyValidator;
    }

}
