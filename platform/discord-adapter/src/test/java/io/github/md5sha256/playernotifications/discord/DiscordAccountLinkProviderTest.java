package io.github.md5sha256.playernotifications.discord;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The adapter between the host's {@link io.github.md5sha256.playernotifications.api.link.AccountLinkProvider}
 * contract and {@link DiscordLinkFlow}, which holds all the actual logic.
 */
class DiscordAccountLinkProviderTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000bb");

    private FakeDiscordAccountLinkStore store;
    private DiscordLinkFlow flow;
    private FakeDiscordDmFailureStore failures;
    private DiscordAccountLinkProvider provider;

    @BeforeEach
    void setUp() {
        this.store = new FakeDiscordAccountLinkStore();
        MutableClock clock = new MutableClock(Instant.parse("2026-07-30T00:00:00Z"));
        LinkCodeService codes = new LinkCodeService(Duration.ofMinutes(10), clock);
        this.flow = new DiscordLinkFlow(this.store, codes,
                Logger.getLogger(DiscordAccountLinkProviderTest.class.getName()));
        this.failures = new FakeDiscordDmFailureStore();
        DiscordDmPauseControl pauses = new DiscordDmPauseControl(new EmbeddedDiscordAccountProvider(this.store),
                this.failures, 2, Logger.getLogger(DiscordAccountLinkProviderTest.class.getName()));
        this.provider = new DiscordAccountLinkProvider(this.flow, pauses);
    }

    private static @NotNull String plain(@NotNull Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    @Test
    @DisplayName("registers under the 'discord' provider key")
    void hasDiscordProviderKey() {
        Assertions.assertEquals("discord", this.provider.providerKey());
    }

    @Test
    @DisplayName("names itself Discord in player-facing text")
    void displaysAsDiscord() {
        Assertions.assertEquals("Discord", plain(this.provider.displayName()));
    }

    @Test
    @DisplayName("begin delegates to the flow and issues a code")
    void beginDelegates() {
        String reply = plain(this.provider.begin(PLAYER));

        // The flow's begin() is the only thing that issues a code, so its wording proves delegation.
        Assertions.assertTrue(reply.contains("Your Discord link code is"), reply);
    }

    @Test
    @DisplayName("status delegates to the flow and reports the stored link")
    void statusDelegates() {
        this.store.link(PLAYER, 12345L);

        String reply = plain(this.provider.status(PLAYER));

        Assertions.assertTrue(reply.contains("12345"), reply);
    }

    @Test
    @DisplayName("unlink delegates to the flow and removes the stored link")
    void unlinkDelegates() {
        this.store.link(PLAYER, 12345L);

        String reply = plain(this.provider.unlink(PLAYER));

        Assertions.assertTrue(reply.contains("unlinked"), reply);
        Assertions.assertTrue(this.store.discordIdFor(PLAYER).isEmpty());
    }

    @Test
    @DisplayName("unlink on an unlinked player says so rather than failing")
    void unlinkWithoutLinkIsExplained() {
        Assertions.assertTrue(plain(this.provider.unlink(PLAYER)).contains("not linked"));
    }

    @Test
    @DisplayName("status adds the paused line, naming the resume command, when DMs are paused")
    void statusShowsAPause() {
        this.store.link(PLAYER, 12345L);
        this.failures.put(12345L, new DmFailureState(3, true));

        String reply = plain(this.provider.status(PLAYER));

        Assertions.assertTrue(reply.contains("12345"), reply);
        Assertions.assertTrue(reply.contains(DiscordDmPauseControl.RESUME_COMMAND), reply);
    }

    @Test
    @DisplayName("status says nothing about pausing when DMs are flowing")
    void statusWithoutAPause() {
        this.store.link(PLAYER, 12345L);

        Assertions.assertFalse(plain(this.provider.status(PLAYER)).contains(DiscordDmPauseControl.RESUME_COMMAND));
    }

    @Test
    @DisplayName("resume is the medium's, not the link provider's")
    void linkProviderDoesNotOfferResume() {
        this.store.link(PLAYER, 12345L);
        this.failures.put(12345L, new DmFailureState(3, true));

        Assertions.assertTrue(this.provider.resume(PLAYER).isEmpty());
        Assertions.assertTrue(this.failures.state(12345L).paused());
    }
}
