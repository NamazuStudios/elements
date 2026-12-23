package dev.getelements.elements.dao.mongo.test;

import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.dao.ApplicationConfigurationDao;
import dev.getelements.elements.sdk.dao.MultiMatchDao;
import dev.getelements.elements.sdk.dao.UniqueCodeDao;
import dev.getelements.elements.sdk.model.application.Application;
import dev.getelements.elements.sdk.model.application.MatchmakingApplicationConfiguration;
import dev.getelements.elements.sdk.model.exception.DuplicateProfileException;
import dev.getelements.elements.sdk.model.exception.InvalidDataException;
import dev.getelements.elements.sdk.model.exception.InvalidMultiMatchPhaseException;
import dev.getelements.elements.sdk.model.exception.MultiMatchNotFoundException;
import dev.getelements.elements.sdk.model.exception.profile.ProfileNotFoundException;
import dev.getelements.elements.sdk.model.match.MultiMatch;
import dev.getelements.elements.sdk.model.profile.Profile;
import dev.getelements.elements.sdk.model.ucode.UniqueCode;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.bson.types.ObjectId;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Guice;
import org.testng.annotations.Test;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.getelements.elements.sdk.ElementRegistry.ROOT;
import static dev.getelements.elements.sdk.dao.MultiMatchDao.*;
import static dev.getelements.elements.sdk.model.match.MultiMatchStatus.*;
import static org.testng.Assert.*;

@Guice(modules = IntegrationTestModule.class)
public class MongoMultiMatchDaoTest {

    private static final int TEST_USER_COUNT = 100;

    private static final int TEST_MATCH_COUNT = 15;

    @Inject
    private MultiMatchDao multiMatchDao;

    @Inject
    private UserTestFactory userTestFactory;

    @Inject
    private ProfileTestFactory profileTestFactory;

    @Inject
    private ApplicationTestFactory applicationTestFactory;

    @Inject
    private ApplicationConfigurationDao applicationConfigurationDao;

    @Inject
    @Named(ROOT)
    private ElementRegistry elementRegistry;

    private Application application;

    private MatchmakingApplicationConfiguration applicationConfiguration;

    private final List<Profile> profiles = new CopyOnWriteArrayList<>();

    private final List<MultiMatch> matches = new CopyOnWriteArrayList<>();

    private final List<MultiMatch> deletedMatches = new CopyOnWriteArrayList<>();

    private final List<MultiMatch> expiredMatches = new CopyOnWriteArrayList<>();

    private final List<UniqueCode> joinCodes = new CopyOnWriteArrayList<>();

    private final Map<String, Set<Profile>> profilesByMatch = new ConcurrentHashMap<>();

    private final AtomicInteger metadataInvocationCounter = new AtomicInteger();

    @DataProvider
    public Object[][] allMatches() {
        return matches.stream()
                .map(m -> new Object[]{m})
                .toArray(Object[][]::new);
    }

    @DataProvider
    public Object[][] allJoinCodes() {
        return joinCodes.stream()
                .map(c -> new Object[]{c})
                .toArray(Object[][]::new);
    }

    @DataProvider
    public Object[][] lowerMatches() {
        final var count = matches.size() / 2;
        return matches.stream()
                .limit(count)
                .map(m -> new Object[]{m})
                .toArray(Object[][]::new);
    }

    @DataProvider
    public Object[][] upperMatches() {
        final var count = matches.size() / 2;
        return matches.stream()
                .skip(count)
                .map(m -> new Object[]{m})
                .toArray(Object[][]::new);
    }

    @DataProvider
    public Object[][] allMatchesAndProfiles() {
        return matches.stream()
                .flatMap(m -> profiles.stream().map(p -> new Object[] {m, p}))
                .toArray(Object[][]::new);
    }

    @DataProvider
    public Object[][] allMatchesAndLowerProfiles() {

        final var count = profiles.size() / 2;

        return matches.stream()
                .flatMap(m -> profiles.stream()
                        .limit(count)
                        .map(p -> new Object[] {m, p})
                )
                .toArray(Object[][]::new);

    }

    @DataProvider
    public Object[][] allMatchesAndUpperProfiles() {

        final var count = profiles.size() / 2;

        return matches.stream()
                .flatMap(m -> profiles.stream()
                        .skip(count)
                        .map(p -> new Object[] {m, p})
                )
                .toArray(Object[][]::new);

    }

    @BeforeClass
    public void setUpApplication() {
        application = applicationTestFactory.createMockApplication("Test Multi Match Application");
    }

    @BeforeClass(dependsOnMethods = "setUpApplication")
    public void setupProfiles() {
        for (int i = 0; i < TEST_USER_COUNT; ++i) {
            final var user = userTestFactory.createTestUser();
            final var profile = profileTestFactory.makeMockProfile(user, application);
            profiles.add(profile);
        }
    }

    @BeforeClass
    public void setupEventHandlers() {
        elementRegistry.onEvent(ev -> {
            switch (ev.getEventName()) {
                case MULTI_MATCH_CREATED -> onCreate(ev.getEventArgument(0));
                case MULTI_MATCH_UPDATED -> onUpdate(ev.getEventArgument(0));
                case MULTI_MATCH_ADD_PROFILE -> onAddProfile(
                        ev.getEventArgument(0, MultiMatch.class),
                        ev.getEventArgument(1, Profile.class)
                );
                case MULTI_MATCH_REMOVE_PROFILE -> onRemoveProfile(
                        ev.getEventArgument(0, MultiMatch.class),
                        ev.getEventArgument(1, Profile.class)
                );
                case MULTI_MATCH_EXPIRED -> onExpire(ev.getEventArgument(0));
                case MULTI_MATCH_DELETED -> onDelete(ev.getEventArgument(0));
            }
        });
    }

    private void onCreate(final MultiMatch match) {

        matches.add(match);

        if (match.getJoinCode() != null) {
            joinCodes.add(match.getJoinCode());
        }

    }

    private void onUpdate(final MultiMatch match) {
        final var removed = matches.removeIf(m -> m.getId().equals(match.getId()));
        assertTrue(removed, "Match not found for update: " + match.getId());
        matches.add(match);
    }

    private void onAddProfile(final MultiMatch match, final Profile profile) {
        profilesByMatch.compute(match.getId(), (id, profiles) -> {

            if (profiles == null) {
                profiles = new HashSet<>();
                profiles.add(profile);
            } else {
                profiles = new HashSet<>(profiles);
                assertTrue(profiles.add(profile), "Profile added twice.");
            }

            return profiles;

        });
    }

    private void onRemoveProfile(final MultiMatch match, final Profile profile) {
        profilesByMatch.compute(match.getId(), (id, profiles) -> {

            if (profiles == null) {
                profiles = new HashSet<>();
                profiles.add(profile);
            } else {
                profiles = new HashSet<>(profiles);
                assertTrue(profiles.remove(profile), "Profile not previously added.");
            }

            return profiles.isEmpty() ? null : profiles;

        });
    }

    private void onExpire(final MultiMatch match) {
        expiredMatches.add(match);
    }

    private void onDelete(final MultiMatch match) {
        deletedMatches.add(match);
        profilesByMatch.remove(match.getId());
    }

    @BeforeClass(dependsOnMethods = "setUpApplication")
    public void setupApplicationConfiguration() {

        final var config = new MatchmakingApplicationConfiguration();
        config.setName("test_multi_match");
        config.setDescription("Test Multi Match");
        config.setParent(application);
        config.setMaxProfiles(TEST_USER_COUNT);

        applicationConfiguration = applicationConfigurationDao.createApplicationConfiguration(
                application.getId(),
                config
        );

    }

    /**
     * Verifies that match expiry is computed as epoch-millisecond absolute time, not a raw-seconds offset.
     *
     * If timeoutSeconds=1000 but the DAO adds it directly in milliseconds (1000ms = 1 second), the expiry
     * would be only ~1 second in the future instead of ~1000 seconds.  The assertion window of ±5 s leaves
     * plenty of room for test-harness latency while still catching any unit-conversion mistake.
     */
    @Test(groups = "expiryCalculation", dependsOnGroups = "postDeleteMultiMatches")
    public void testCreateMultiMatchExpiryIsConvertedToMillis() {

        final int timeoutSeconds = 1000;

        final var config = new MatchmakingApplicationConfiguration();
        config.setName("test_expiry_conversion");
        config.setParent(application);
        config.setMaxProfiles(2);
        config.setTimeoutSeconds(timeoutSeconds);

        final var savedConfig = applicationConfigurationDao.createApplicationConfiguration(
                application.getId(),
                config
        );

        final var match = new MultiMatch();
        match.setStatus(OPEN);
        match.setConfiguration(savedConfig);

        final long beforeCreate = System.currentTimeMillis();
        final var result = multiMatchDao.createMultiMatch(match);
        final long afterCreate = System.currentTimeMillis();

        assertNotNull(result.getExpiry(), "Match expiry must not be null");

        final long minExpected = beforeCreate + (long) (timeoutSeconds - 5) * 1000L;
        final long maxExpected = afterCreate  + (long) (timeoutSeconds + 5) * 1000L;

        assertTrue(
            result.getExpiry() >= minExpected,
            "Expiry is too soon — likely timeoutSeconds was added directly in milliseconds rather than converted. " +
            "expiry=" + result.getExpiry() + " minExpected=" + minExpected
        );
        assertTrue(
            result.getExpiry() <= maxExpected,
            "Expiry is unexpectedly far in the future. expiry=" + result.getExpiry() + " maxExpected=" + maxExpected
        );

        multiMatchDao.deleteMultiMatch(result.getId());

    }

    @Test(groups = "createMultiMatch", threadPoolSize = 10, invocationCount = TEST_MATCH_COUNT)
    public void testCreateMultiMatch() {

        final var match = new MultiMatch();
        match.setStatus(OPEN);
        match.setConfiguration(applicationConfiguration);

        final var result = multiMatchDao.createMultiMatch(match);
        assertNotNull(result.getId());
        assertEquals(result.getStatus(), match.getStatus());
        assertEquals(result.getMetadata(), match.getMetadata());
        assertEquals(result.getConfiguration(), match.getConfiguration());
        assertNull(result.getJoinCode());

    }

    @Test(groups = "createMultiMatch", threadPoolSize = 10, invocationCount = TEST_MATCH_COUNT)
    public void testCreateMultiMatchWithJoinCode() {

        final var match = new MultiMatch();
        match.setStatus(OPEN);
        match.setConfiguration(applicationConfiguration);

        final var generationParameters = UniqueCodeDao.GenerationParameters.defaults();
        final var result = multiMatchDao.createMultiMatch(match, generationParameters);
        assertNotNull(result.getId());
        assertEquals(result.getStatus(), match.getStatus());
        assertEquals(result.getMetadata(), match.getMetadata());
        assertEquals(result.getConfiguration(), match.getConfiguration());
        assertNotNull(result.getJoinCode());

    }

    @Test(groups = "createMultiMatch",
          dependsOnMethods = {"testCreateMultiMatch", "testCreateMultiMatchWithJoinCode"})
    public void testAllCreatedProperly() {
        assertEquals(
                matches.size(),
                TEST_MATCH_COUNT * 2,
                "Expected " + TEST_MATCH_COUNT * 2 + " matches to be created."
        );
    }

    @Test(groups = "createMultiMatch",
          dependsOnMethods = "testCreateMultiMatch")
    public void testOldestMatchIsSearchable() {

        final var someProfile = profiles.get(0);

        final var oldestAvailable = multiMatchDao.findOldestAvailableMultiMatchCandidate(
                applicationConfiguration,
                someProfile.getId(),
                ""
        );

        assertTrue(oldestAvailable.isPresent(), "Expected to find an available match.");

    }

    @Test(
            threadPoolSize = 10,
            groups = "addProfilesToMultiMatch",
            dependsOnGroups = "createMultiMatch",
            dataProvider = "allMatchesAndProfiles"
    )
    public void testAddProfileToMultiMatch(final MultiMatch match, final Profile profile) {

        final var result = multiMatchDao.addProfile(match.getId(), profile);

        final var full = profilesByMatch.get(match.getId()).size() == match.getConfiguration().getMaxProfiles();

        if (full) {
            assertEquals(result.getCount(), match.getConfiguration().getMaxProfiles());
            assertEquals(result.getStatus(), FULL, "Match status not updated correctly.");
        } else {
            assertTrue(result.getCount() < match.getConfiguration().getMaxProfiles());
            assertEquals(result.getStatus(), OPEN, "Match status not updated correctly.");
        }

        final var expected = full
                ? InvalidDataException.class
                : DuplicateProfileException.class;

        assertThrows(expected, () -> multiMatchDao.addProfile(match.getId(), profile));

        final var fetched = multiMatchDao.getMultiMatch(match.getId());
        assertEquals(fetched.getStatus(), full ? FULL : OPEN, "Match status not updated correctly on fetch.");

        final var candidate = multiMatchDao.findOldestAvailableMultiMatchCandidate(
                applicationConfiguration,
                profile.getId(),
                ""
        );

        // Checks that the same match is not returned as a candidate since the profile is already in it. Additionally,
        // if we are on the edge case where all matches are full then it is valid to not find any candidate.
        candidate.ifPresent(multiMatch -> assertNotEquals(multiMatch.getId(), match.getId()));

    }

    @Test(
            threadPoolSize = 10,
            groups = "addProfilesToMultiMatch",
            dependsOnGroups = "createMultiMatch",
            dataProvider = "allMatches",
            dependsOnMethods = "testAddProfileToMultiMatch"
    )
    public void testProfilesWereAddedToMultiMatch(final MultiMatch match) {
        final var actual = multiMatchDao.getProfiles(match.getId());
        final var expected = profilesByMatch.get(match.getId());
        assertEquals(actual.size(), expected.size(), "Profile count mismatch for match: " + match.getId());
        assertTrue(expected.containsAll(actual), "Expected profiles not found in match: " + match.getId());
    }

    @Test(groups = "matchMetadata", dependsOnGroups = "createMultiMatch")
    public void testUpdateMultiMatchMetadata() {
        final var match = matches.get(0);
        final var metadata = Map.<String, Object>of("requireTwitchLogin", true, "hostNote", "alpha");
        final var updated = multiMatchDao.updateMultiMatchMetadata(match.getId(), metadata);
        assertEquals(updated.getMetadata().get("requireTwitchLogin"), true);
        assertEquals(updated.getMetadata().get("hostNote"), "alpha");

        final var fetched = multiMatchDao.getMultiMatch(match.getId());
        assertEquals(fetched.getMetadata().get("requireTwitchLogin"), true);
        assertEquals(fetched.getMetadata().get("hostNote"), "alpha");
    }

    @Test(
            groups = "matchMetadata",
            dependsOnGroups = "createMultiMatch",
            threadPoolSize = 8,
            invocationCount = 16
    )
    public void testConcurrentMetadataWritesAreNotLost() {
        final var match = matches.get(1);
        final var invocation = metadataInvocationCounter.getAndIncrement();
        // Two concurrent single-key writers racing each other: one $set merge, one $addToSet.
        multiMatchDao.updateMultiMatchMetadata(match.getId(), Map.<String, Object>of("writer" + invocation, invocation));
        multiMatchDao.addToMultiMatchMetadata(match.getId(), "concurrentList", invocation);
    }

    @Test(
            groups = "matchMetadata",
            dependsOnGroups = "createMultiMatch",
            dependsOnMethods = "testConcurrentMetadataWritesAreNotLost"
    )
    public void testConcurrentMetadataWritesLanded() {
        final var fetched = multiMatchDao.getMultiMatch(matches.get(1).getId());
        final var metadata = fetched.getMetadata();
        assertNotNull(metadata, "Metadata was never written.");

        // 16 concurrent single-key merges: none may be lost.
        for (var i = 0; i < 16; i++) {
            assertEquals(metadata.get("writer" + i), i, "Concurrent metadata write was lost for key: writer" + i);
        }

        // 16 concurrent $addToSet values: none may be lost, none may be duplicated.
        final var list = (List<?>) metadata.get("concurrentList");
        assertNotNull(list, "Concurrent metadata list was never written.");
        assertEquals(list.size(), 16, "Concurrent $addToSet lost (or duplicated) values.");
        assertEquals(list.stream().distinct().count(), 16L, "Concurrent $addToSet duplicated values.");
    }

    @Test(groups = "matchMetadata", dependsOnGroups = "createMultiMatch")
    public void testAddRemoveMultiMatchMetadataList() {
        final var match = matches.get(2);
        var updated = multiMatchDao.addToMultiMatchMetadata(match.getId(), "kickedProfileIds", "profile-a");
        updated = multiMatchDao.addToMultiMatchMetadata(match.getId(), "kickedProfileIds", "profile-b");
        var list = (List<?>) updated.getMetadata().get("kickedProfileIds");
        assertEquals(list.size(), 2);

        // $addToSet never duplicates.
        updated = multiMatchDao.addToMultiMatchMetadata(match.getId(), "kickedProfileIds", "profile-a");
        list = (List<?>) updated.getMetadata().get("kickedProfileIds");
        assertEquals(list.size(), 2);

        // $pull removes exactly the matching value.
        updated = multiMatchDao.removeFromMultiMatchMetadata(match.getId(), "kickedProfileIds", "profile-a");
        list = (List<?>) updated.getMetadata().get("kickedProfileIds");
        assertEquals(list.size(), 1);
        assertEquals(list.get(0), "profile-b");
    }

    @Test(groups = "matchMetadata", dependsOnGroups = "createMultiMatch")
    public void testMetadataKeyValidation() {
        final var match = matches.get(3);
        assertThrows(InvalidDataException.class,
                () -> multiMatchDao.updateMultiMatchMetadata(match.getId(), Map.<String, Object>of("bad.key", 1)));
        assertThrows(InvalidDataException.class,
                () -> multiMatchDao.addToMultiMatchMetadata(match.getId(), "bad key", 1));
        assertThrows(InvalidDataException.class,
                () -> multiMatchDao.removeFromMultiMatchMetadata(match.getId(), "bad$key", 1));
    }

    @Test(groups = "matchMetadata", dependsOnGroups = "createMultiMatch")
    public void testMetadataNotFoundForUnknownMatch() {
        final var unknownId = new ObjectId().toHexString();
        assertThrows(MultiMatchNotFoundException.class,
                () -> multiMatchDao.updateMultiMatchMetadata(unknownId, Map.<String, Object>of("a", 1)));
        assertThrows(MultiMatchNotFoundException.class,
                () -> multiMatchDao.addToMultiMatchMetadata(unknownId, "a", 1));
        assertThrows(MultiMatchNotFoundException.class,
                () -> multiMatchDao.removeFromMultiMatchMetadata(unknownId, "a", 1));
    }

    @Test(
            groups = "addProfilesToMultiMatch",
            dependsOnGroups = "createMultiMatch",
            dependsOnMethods = "testProfilesWereAddedToMultiMatch",
            dataProvider = "allMatches"
    )
    public void testCloseMatch(final MultiMatch match) {

        final var updated = multiMatchDao.closeMatch(match.getId());
        assertEquals(updated.getStatus(), CLOSED, "Match not closed properly: " + match.getId());

        final var someProfile = profiles.get(0);
        assertThrows(InvalidMultiMatchPhaseException.class, () -> multiMatchDao.addProfile(match.getId(), someProfile));

        final var fetched = multiMatchDao.getMultiMatch(match.getId());
        assertEquals(fetched.getStatus(), CLOSED, "Match status not updated correctly on fetch.");

        final var candidate = multiMatchDao.findOldestAvailableMultiMatchCandidate(
                applicationConfiguration,
                someProfile.getId(),
                ""
        );

        // Checks that the same match is not returned as a candidate because the match is closed. Additionally,
        // if we are on the edge case where all matches are full then it is valid to not find any candidate.
        candidate.ifPresent(multiMatch -> assertNotEquals(multiMatch.getId(), match.getId()));

    }

    @Test(
            groups = "addProfilesToMultiMatch",
            dependsOnGroups = "createMultiMatch",
            dataProvider = "allMatches"
    )
    public void testRefreshMatch(final MultiMatch match) {
        final var refreshed = multiMatchDao.refreshMatch(match.getId());
        assertNotNull(refreshed);
        assertNotNull(refreshed.getExpiry());
        assertTrue(match.getExpiry().longValue() > System.currentTimeMillis());
    }

    @Test(
            threadPoolSize = 10,
            groups = "removeProfilesFromMultiMatch",
            dependsOnGroups = "addProfilesToMultiMatch",
            dataProvider = "allMatchesAndLowerProfiles"
    )
    public void testRemoveProfileFromMultiMatch(final MultiMatch match, final Profile profile) {
        multiMatchDao.removeProfile(match.getId(), profile);
    }

    @Test(
            threadPoolSize = 10,
            groups = "removeProfilesFromMultiMatch",
            dependsOnGroups = "addProfilesToMultiMatch",
            dependsOnMethods = "testRemoveProfileFromMultiMatch",
            dataProvider = "allMatchesAndLowerProfiles",
            expectedExceptions = ProfileNotFoundException.class
    )
    public void testDoubleRemoveProfileFromMultiMatch(final MultiMatch match, final Profile profile) {
        multiMatchDao.removeProfile(match.getId(), profile);
    }

    @Test(
            threadPoolSize = 10,
            groups = "removeProfilesFromMultiMatch",
            dependsOnGroups = "addProfilesToMultiMatch",
            dependsOnMethods = "testDoubleRemoveProfileFromMultiMatch",
            dataProvider = "allMatches"
    )
    public void testProfilesWereRemovedFromMultiMatch(final MultiMatch match) {
        final var actual = multiMatchDao.getProfiles(match.getId());
        final var expected = profilesByMatch.get(match.getId());
        assertEquals(actual.size(), expected.size(), "Profile count mismatch for match: " + match.getId());
        assertTrue(expected.containsAll(actual), "Expected profiles not found in match: " + match.getId());
    }

    @Test(
            threadPoolSize = 10,
            groups = "removeProfilesFromMultiMatch",
            dependsOnGroups = "addProfilesToMultiMatch",
            dependsOnMethods = "testRemoveProfileFromMultiMatch",
            dataProvider = "allMatches"
    )
    public void testClosedMatchesWillNotAppear(final MultiMatch match) {

        final var someProfile = profiles.get(0);

        final var candidate = multiMatchDao.findOldestAvailableMultiMatchCandidate(
                applicationConfiguration,
                someProfile.getId(),
                ""
        );

        // Checks that the same match is not returned as a candidate because the match is closed and profiles were
        // removed. At this point in the test there should be no matches available and open.
        assertTrue(candidate.isEmpty(), "Unexpected match candidate: " + match.getId());

    }

    @Test(
            threadPoolSize = 10,
            groups = "updateMultiMatch",
            dependsOnGroups = "removeProfilesFromMultiMatch",
            dataProvider = "allMatches"
    )
    public void testUpdateMultiMatch(final MultiMatch match) {
        match.setStatus(CLOSED);
        multiMatchDao.updateMultiMatch(match.getId(), match);
    }
    @Test(
            threadPoolSize = 10,
            groups = "updateMultiMatch",
            dependsOnGroups = "removeProfilesFromMultiMatch",
            expectedExceptions = MultiMatchNotFoundException.class
    )
    public void testUpdateNonExistantMultiMatch() {
        final var match = new MultiMatch();
        match.setId(new ObjectId().toHexString());
        match.setStatus(CLOSED);
        match.setConfiguration(applicationConfiguration);
        multiMatchDao.updateMultiMatch(match.getId(), match);
    }

    @Test(
            threadPoolSize = 10,
            groups = "updateMultiMatch",
            dependsOnGroups = "removeProfilesFromMultiMatch",
            dependsOnMethods = "testUpdateMultiMatch"
    )
    public void testMultiMatchesUpdated() {
        matches.forEach(m -> assertEquals(m.getStatus(), CLOSED));
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch",
            dataProvider = "allMatches"
    )
    public void testFindMultiMatch(final MultiMatch match) {
        final var actual = multiMatchDao.findMultiMatch(match.getId()).get();
        assertEquals(actual, match, "Match not found: " + match.getId());
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch",
            dataProvider = "allMatches"
    )
    public void testGetMultiMatch(final MultiMatch match) {
        final var actual = multiMatchDao.getMultiMatch(match.getId());
        assertEquals(actual, match, "Match not found: " + match.getId());
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch",
            dataProvider = "allJoinCodes"
    )
    public void testFindMultiMatchByJoinCode(final UniqueCode joinCode) {
        final var actual = multiMatchDao.findMultiMatchByJoinCode(joinCode.getId()).get();
        assertEquals(actual.getJoinCode().getId(), joinCode.getId(), "Match not found: " + joinCode.getId());
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch",
            dataProvider = "allJoinCodes"
    )
    public void testGetMultiMatchByJoinCode(final UniqueCode joinCode) {
        final var actual = multiMatchDao.getMultiMatchByJoinCode(joinCode.getId());
        assertEquals(actual.getJoinCode().getId(), joinCode.getId(), "Match not found: " + joinCode.getId());
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch"
    )
    public void testGetAllMultiMatches() {
        final var allMatches = multiMatchDao.getAllMultiMatches();
        assertEquals(allMatches.size(), matches.size(), "Mismatch in number of matches retrieved.");
        for (final var match : matches) {
            assertTrue(allMatches.contains(match), "Expected match not found: " + match.getId());
        }
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch",
            expectedExceptions = MultiMatchNotFoundException.class
    )
    public void testGetMultiMatchNotFound() {
        multiMatchDao.getMultiMatch(new ObjectId().toHexString());
    }

    @Test(
            threadPoolSize = 10,
            groups = "getMultiMatches",
            dependsOnGroups = "updateMultiMatch"
    )
    public void testFindMultiMatchNotFound() {
        final var result = multiMatchDao.findMultiMatch(new ObjectId().toHexString());
        assertFalse(result.isPresent(), "MultiMatch found when none was expected: " + result);
    }

    @Test(
            threadPoolSize = 10,
            groups = "expireMultiMatches",
            dependsOnGroups = "getMultiMatches",
            dataProvider = "allMatches"
    )
    public void testEnd(final MultiMatch match) {
        final var result = multiMatchDao.endMatch(match.getId());
        assertEquals(result.getStatus(), ENDED, "Match not found: " + match.getId());
    }

    @Test(
            threadPoolSize = 10,
            groups = "deleteMultiMatches",
            dependsOnGroups = "expireMultiMatches",
            dataProvider = "lowerMatches"
    )
    public void testDeleteMultiMatch(final MultiMatch match) {
        multiMatchDao.deleteMultiMatch(match.getId());
        assertFalse(multiMatchDao.tryDeleteMultiMatch(match.getId()));
        assertThrows(MultiMatchNotFoundException.class, () -> multiMatchDao.getProfiles(match.getId()));
        assertThrows(MultiMatchNotFoundException.class, () -> multiMatchDao.getMultiMatch(match.getId()));
        assertThrows(MultiMatchNotFoundException.class, () -> multiMatchDao.deleteMultiMatch(match.getId()));
    }

    @Test(
            threadPoolSize = 10,
            groups = "deleteMultiMatches",
            dependsOnGroups = "expireMultiMatches",
            dataProvider = "upperMatches"
    )
    public void testTryDeleteMultiMatch(final MultiMatch match) {
        assertTrue(multiMatchDao.tryDeleteMultiMatch(match.getId()));
        assertFalse(multiMatchDao.tryDeleteMultiMatch(match.getId()));
        assertThrows(MultiMatchNotFoundException.class, () -> multiMatchDao.getProfiles(match.getId()));
        assertThrows(MultiMatchNotFoundException.class, () -> multiMatchDao.getMultiMatch(match.getId()));
        assertThrows(MultiMatchNotFoundException.class, () -> multiMatchDao.deleteMultiMatch(match.getId()));
    }

    @Test(
            groups = "postDeleteMultiMatches",
            dependsOnGroups = "deleteMultiMatches"
    )
    public void checkDeletedMultiMatches() {

        assertEquals(deletedMatches.size(), TEST_MATCH_COUNT * 2, "Expected all of the matches to be deleted.");

        for (final var match : matches) {
            assertTrue(deletedMatches
                    .stream()
                    .anyMatch(m -> m.getId().equals(match.getId())),
                    "Match not deleted: " + match.getId()
            );
        }

        for (final var deleted : deletedMatches) {
            assertFalse(profilesByMatch.containsKey(deleted.getId()), "Profiles not removed for match: " + deleted.getId());
        }

    }

}
