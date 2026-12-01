package io.github.md5sha256.playernotifications.discord;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

class DiscordDmPauseControlTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
    private static final long DISCORD_ID = 4242L;
    private static final int LIMIT = 2;
    private static final Logger LOGGER = Logger.getLogger(DiscordDmPauseControlTest.class.getName());

    static {
        // The store-failure tests provoke logged warnings on purpose.
        LOGGER.setLevel(Level.OFF);
    }

    /** Resolves {@link #PLAYER} only, the way any link source in the chain would. */
    private record OneLink(Optional<Long> discordId) implements DiscordAccountProvider {

        @Override
        public String providerKey() {
            return "one";
        }

        @Override
        public Optional<Long> discordIdFor(UUID playerUuid) {
            return PLAYER.equals(playerUuid) ? this.discordId : Optional.empty();
        }
    }

    private FakeDiscordDmFailureStore failures;
    private DiscordDmPauseControl control;

    @BeforeEach
    void setUp() {
        this.failures = new FakeDiscordDmFailureStore();
        this.control = new DiscordDmPauseControl(new OneLink(Optional.of(DISCORD_ID)), this.failures, LIMIT, LOGGER);
    }

    private static String lower(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component).toLowerCase(Locale.ROOT);
    }

    @Test
    @DisplayName("resume for an unlinked player says they are not linked")
    void resumeWhenNotLinked() {
        DiscordDmPauseControl unlinked =
                new DiscordDmPauseControl(new OneLink(Optional.empty()), this.failures, LIMIT, LOGGER);

        Assertions.assertTrue(lower(unlinked.resume(PLAYER)).contains("not linked"));
    }

    @Test
    @DisplayName("resume when nothing is paused says DMs are already on and changes nothing")
    void resumeWhenNotPaused() {
        this.failures.put(DISCORD_ID, new DmFailureState(1, false));

        Assertions.assertTrue(lower(this.control.resume(PLAYER)).contains("already on"));
        Assertions.assertEquals(new DmFailureState(1, false), this.failures.state(DISCORD_ID));
    }

    @Test
    @DisplayName("resume unpauses one short of the limit, leaving one failure of slack")
    void resumeUnpausesAtTheLimit() {
        this.failures.put(DISCORD_ID, new DmFailureState(3, true));

        Assertions.assertTrue(lower(this.control.resume(PLAYER)).contains("back on"));
        Assertions.assertEquals(new DmFailureState(LIMIT - 1, false), this.failures.state(DISCORD_ID));
    }

    @Test
    @DisplayName("resume on a store failure asks the player to try again")
    void resumeOnAStoreFailureSaysTryAgain() {
        this.failures.failNext = true;

        Assertions.assertTrue(lower(this.control.resume(PLAYER)).contains("try again"));
    }

    @Test
    @DisplayName("the paused notice appears only while paused, and names the resume command")
    void pausedNoticeOnlyWhenPaused() {
        Assertions.assertEquals(Optional.empty(), this.control.pausedNotice(PLAYER));

        this.failures.put(DISCORD_ID, new DmFailureState(3, true));

        String notice = lower(this.control.pausedNotice(PLAYER).orElseThrow());
        Assertions.assertTrue(notice.contains(DiscordDmPauseControl.RESUME_COMMAND), notice);
    }

    @Test
    @DisplayName("no paused notice for an unlinked player")
    void pausedNoticeForAnUnlinkedPlayer() {
        DiscordDmPauseControl unlinked =
                new DiscordDmPauseControl(new OneLink(Optional.empty()), this.failures, LIMIT, LOGGER);

        Assertions.assertEquals(Optional.empty(), unlinked.pausedNotice(PLAYER));
    }

    @Test
    @DisplayName("a store failure suppresses the notice rather than throwing")
    void pausedNoticeSwallowsStoreFailures() {
        this.failures.failNext = true;

        Assertions.assertEquals(Optional.empty(), this.control.pausedNotice(PLAYER));
    }

    @Test
    @DisplayName("the resume command named in every reminder is the medium's")
    void resumeCommandIsTheMediums() {
        Assertions.assertEquals("/notifications resume discord", DiscordDmPauseControl.RESUME_COMMAND);
    }
}
