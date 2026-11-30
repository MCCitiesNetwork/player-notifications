package io.github.md5sha256.playernotifications.discord;

import io.github.md5sha256.playernotifications.core.database.Database;
import io.github.md5sha256.playernotifications.discord.schema.DiscordSchemaTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;

/**
 * The DM failure store against a real MariaDB: the upsert and the conditional pause are SQL a fake
 * cannot vouch for.
 */
class DatabaseDiscordDmFailureStoreTest {

    private static final long ID = 123456789012345678L;
    private static final long OTHER = 223456789012345678L;

    private Database database;
    private DatabaseDiscordDmFailureStore store;

    @BeforeEach
    void setUp() throws Exception {
        this.database = DiscordSchemaTestSupport.migratedDatabase();
        this.store = new DatabaseDiscordDmFailureStore(this.database, Clock.systemUTC());
    }

    @AfterEach
    void tearDown() throws Exception {
        this.database.close();
    }

    @Test
    @DisplayName("an id with no failures is clean")
    void anUnknownIdIsClean() {
        Assertions.assertEquals(DmFailureState.CLEAN, this.store.state(ID));
    }

    @Test
    @DisplayName("failures count up and pause only once the count exceeds the limit")
    void failuresCountAndPauseOnlyPastTheLimit() {
        Assertions.assertEquals(new DmFailureState(1, false), this.store.recordFailure(ID, 2));
        Assertions.assertEquals(new DmFailureState(2, false), this.store.recordFailure(ID, 2));
        Assertions.assertEquals(new DmFailureState(3, true), this.store.recordFailure(ID, 2));
        Assertions.assertEquals(new DmFailureState(3, true), this.store.state(ID));
    }

    @Test
    @DisplayName("a limit of zero pauses on the first failure")
    void aLimitOfZeroPausesOnTheFirstFailure() {
        Assertions.assertTrue(this.store.recordFailure(ID, 0).paused());
    }

    @Test
    @DisplayName("reset clears the count")
    void resetClearsTheRow() {
        this.store.recordFailure(ID, 2);

        this.store.reset(ID);

        Assertions.assertEquals(DmFailureState.CLEAN, this.store.state(ID));
    }

    @Test
    @DisplayName("resume unpauses at the limit, so one more failure pauses again")
    void resumeUnpausesAtTheLimitSoOneMoreFailureRepauses() {
        for (int i = 0; i < 3; i++) {
            this.store.recordFailure(ID, 2);
        }

        Assertions.assertTrue(this.store.resume(ID, 2));
        Assertions.assertEquals(new DmFailureState(2, false), this.store.state(ID));
        Assertions.assertTrue(this.store.recordFailure(ID, 2).paused());
    }

    @Test
    @DisplayName("resume reports false when there is nothing to resume")
    void resumeWithoutARowReportsFalse() {
        Assertions.assertFalse(this.store.resume(ID, 2));
    }

    @Test
    @DisplayName("one Discord id's failures do not touch another's")
    void idsAreIndependent() {
        for (int i = 0; i < 3; i++) {
            this.store.recordFailure(ID, 2);
        }

        Assertions.assertEquals(DmFailureState.CLEAN, this.store.state(OTHER));
    }
}
