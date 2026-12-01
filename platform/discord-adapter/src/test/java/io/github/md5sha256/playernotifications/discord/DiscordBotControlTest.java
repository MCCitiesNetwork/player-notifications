package io.github.md5sha256.playernotifications.discord;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

class DiscordBotControlTest {

    private static final Logger LOGGER = Logger.getLogger(DiscordBotControlTest.class.getName());

    static {
        // Suspension logs at SEVERE and a failing flag at WARNING, both on purpose.
        LOGGER.setLevel(Level.OFF);
    }

    private static final Duration BACKOFF = Duration.ofMinutes(5);

    /** Records every write; set {@link #failNext} to make the next one throw. */
    private static final class RecordingFlag implements DiscordSuspensionFlag {

        private final List<Boolean> writes = new ArrayList<>();
        private boolean failNext;

        @Override
        public void write(boolean suspended) throws IOException {
            if (this.failNext) {
                this.failNext = false;
                throw new IOException("read-only file system");
            }
            this.writes.add(suspended);
        }
    }

    private MutableClock clock;
    private RecordingFlag flag;
    private List<Component> notices;

    @BeforeEach
    void setUp() {
        this.clock = MutableClock.atEpoch();
        this.flag = new RecordingFlag();
        this.notices = new ArrayList<>();
    }

    private DiscordBotControl control(DiscordBotGuard guard) {
        return new DiscordBotControl(guard, this.flag, this.notices::add, this.clock, ZoneOffset.UTC, LOGGER);
    }

    private DiscordBotGuard guard(boolean startSuspended) {
        return new DiscordBotGuard(BACKOFF, 2, startSuspended, this.clock);
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    /** Trips the guard twice — back off, then a failed probe — and hands the transition to the control. */
    private void suspend(DiscordBotGuard guard, DiscordBotControl control) {
        control.handle(guard.failed(guard.tryAcquire().orElseThrow(), "Discord error 429"));
        this.clock.advance(BACKOFF.plusSeconds(1));
        control.handle(guard.failed(guard.tryAcquire().orElseThrow(), "Discord error 40002"));
    }

    @Test
    @DisplayName("a suspension is written to discord.yml and announced to operators")
    void suspensionIsPersistedAndAnnounced() {
        DiscordBotGuard guard = guard(false);
        DiscordBotControl control = control(guard);

        suspend(guard, control);

        Assertions.assertEquals(List.of(true), this.flag.writes);
        Assertions.assertEquals(1, this.notices.size());
        String notice = plain(this.notices.getFirst());
        Assertions.assertTrue(notice.contains("40002"), notice);
        Assertions.assertTrue(notice.contains(DiscordBotControl.ENABLE_COMMAND), notice);
    }

    @Test
    @DisplayName("a backoff is neither written nor announced")
    void aBackoffIsQuiet() {
        DiscordBotGuard guard = guard(false);
        DiscordBotControl control = control(guard);

        control.handle(guard.failed(guard.tryAcquire().orElseThrow(), "429"));

        Assertions.assertEquals(List.of(), this.flag.writes);
        Assertions.assertEquals(List.of(), this.notices);
    }

    @Test
    @DisplayName("a failing write still announces, and the guard stays suspended")
    void aFailingWriteDoesNotLoseTheSuspension() {
        DiscordBotGuard guard = guard(false);
        DiscordBotControl control = control(guard);
        this.flag.failNext = true;

        suspend(guard, control);

        Assertions.assertEquals(1, this.notices.size());
        Assertions.assertEquals(DiscordBotGuard.Phase.SUSPENDED, guard.status().phase());
    }

    @Test
    @DisplayName("enable lifts the suspension and writes false")
    void reenableWritesFalse() {
        DiscordBotGuard guard = guard(false);
        DiscordBotControl control = control(guard);
        suspend(guard, control);

        String reply = plain(control.reenable());

        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, guard.status().phase());
        Assertions.assertEquals(List.of(true, false), this.flag.writes);
        Assertions.assertTrue(reply.contains("back on"), reply);
    }

    @Test
    @DisplayName("enable when nothing was stopped says so")
    void reenableWhenActive() {
        String reply = plain(control(guard(false)).reenable());

        Assertions.assertTrue(reply.contains("already on"), reply);
    }

    @Test
    @DisplayName("enable whose write fails tells the operator to fix discord.yml before a restart")
    void reenableWithAFailingWrite() {
        DiscordBotGuard guard = guard(true);
        DiscordBotControl control = control(guard);
        this.flag.failNext = true;

        String reply = plain(control.reenable());

        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, guard.status().phase());
        Assertions.assertTrue(reply.contains("discord.yml"), reply);
        Assertions.assertTrue(reply.contains(YamlLineSuspensionFlag.KEY), reply);
    }

    @Test
    @DisplayName("status: active")
    void statusActive() {
        String status = plain(control(guard(false)).status());

        Assertions.assertTrue(status.contains("on"), status);
        Assertions.assertFalse(status.contains("suspended"), status);
    }

    @Test
    @DisplayName("status: backing off names the reason and the time left")
    void statusBackingOff() {
        DiscordBotGuard guard = guard(false);
        DiscordBotControl control = control(guard);
        control.handle(guard.failed(guard.tryAcquire().orElseThrow(), "Discord error 429"));
        this.clock.advance(Duration.ofSeconds(60));

        String status = plain(control.status());

        Assertions.assertTrue(status.contains("backing off"), status);
        Assertions.assertTrue(status.contains("Discord error 429"), status);
        Assertions.assertTrue(status.contains("240s"), status);
    }

    @Test
    @DisplayName("status: suspended names when, why, and how to lift it")
    void statusSuspended() {
        DiscordBotGuard guard = guard(false);
        DiscordBotControl control = control(guard);
        suspend(guard, control);

        String status = plain(control.status());

        Assertions.assertTrue(status.contains("suspended"), status);
        Assertions.assertTrue(status.contains("40002"), status);
        Assertions.assertTrue(status.contains("2026-07-30 12:05"), status);
        Assertions.assertTrue(status.contains(DiscordBotControl.ENABLE_COMMAND), status);
    }

    @Test
    @DisplayName("status: suspended at startup points at discord.yml")
    void statusSuspendedFromTheFile() {
        String status = plain(control(guard(true)).status());

        Assertions.assertTrue(status.contains("suspended"), status);
        Assertions.assertTrue(status.contains("discord.yml"), status);
    }
}
