package io.github.md5sha256.playernotifications.discord;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

class DiscordBotGuardTest {

    private static final Duration BACKOFF = Duration.ofMinutes(5);

    private MutableClock clock;
    private DiscordBotGuard guard;

    @BeforeEach
    void setUp() {
        this.clock = MutableClock.atEpoch();
        this.guard = new DiscordBotGuard(BACKOFF, 2, false, this.clock);
    }

    private DiscordBotGuard.Permit acquire() {
        return this.guard.tryAcquire().orElseThrow(() -> new AssertionError("expected a permit"));
    }

    private void pastTheBackoff() {
        this.clock.advance(BACKOFF.plusSeconds(1));
    }

    @Test
    @DisplayName("an active guard hands out permits and is not blocked")
    void activeAllowsSends() {
        Assertions.assertFalse(this.guard.isBlocked());
        Assertions.assertTrue(this.guard.tryAcquire().isPresent());
        Assertions.assertTrue(this.guard.tryAcquire().isPresent(), "active sends are not serialised");
        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
    }

    @Test
    @DisplayName("the first failure backs off every send for the backoff period")
    void firstFailureBacksOff() {
        Assertions.assertEquals(DiscordBotGuard.Transition.BACKED_OFF, this.guard.failed(acquire(), "429"));

        Assertions.assertTrue(this.guard.isBlocked());
        Assertions.assertEquals(Optional.empty(), this.guard.tryAcquire());
        DiscordBotGuard.Status status = this.guard.status();
        Assertions.assertEquals(DiscordBotGuard.Phase.BACKING_OFF, status.phase());
        Assertions.assertEquals(1, status.consecutiveFailures());
        Assertions.assertEquals("429", status.lastFailure());
        Assertions.assertEquals(this.clock.instant().plus(BACKOFF), status.backoffEndsAt());
    }

    @Test
    @DisplayName("still refused one second before the backoff ends")
    void refusesUntilTheBackoffEnds() {
        this.guard.failed(acquire(), "429");
        this.clock.advance(BACKOFF.minusSeconds(1));

        Assertions.assertTrue(this.guard.isBlocked());
        Assertions.assertEquals(Optional.empty(), this.guard.tryAcquire());
    }

    @Test
    @DisplayName("after the backoff exactly one probe is let through")
    void oneProbeAfterTheBackoff() {
        this.guard.failed(acquire(), "429");
        pastTheBackoff();

        Assertions.assertFalse(this.guard.isBlocked());
        DiscordBotGuard.Permit probe = acquire();
        Assertions.assertTrue(probe.probe());
        Assertions.assertEquals(DiscordBotGuard.Phase.PROBING, this.guard.status().phase());
        Assertions.assertTrue(this.guard.isBlocked(), "everyone else waits for the probe");
        Assertions.assertEquals(Optional.empty(), this.guard.tryAcquire());
    }

    @Test
    @DisplayName("a successful probe reactivates and clears the count")
    void probeSuccessReactivates() {
        this.guard.failed(acquire(), "429");
        pastTheBackoff();

        this.guard.succeeded(acquire());

        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
        Assertions.assertEquals(0, this.guard.status().consecutiveFailures());
        // And the count really restarted: the next failure backs off rather than suspending.
        Assertions.assertEquals(DiscordBotGuard.Transition.BACKED_OFF, this.guard.failed(acquire(), "500"));
    }

    @Test
    @DisplayName("a failed probe is the second failure in a row and suspends")
    void probeFailureSuspends() {
        this.guard.failed(acquire(), "429");
        pastTheBackoff();

        Assertions.assertEquals(DiscordBotGuard.Transition.SUSPENDED, this.guard.failed(acquire(), "quarantined"));

        DiscordBotGuard.Status status = this.guard.status();
        Assertions.assertEquals(DiscordBotGuard.Phase.SUSPENDED, status.phase());
        Assertions.assertEquals(2, status.consecutiveFailures());
        Assertions.assertEquals("quarantined", status.lastFailure());
        Assertions.assertEquals(this.clock.instant(), status.suspendedAt());
        this.clock.advance(Duration.ofDays(1));
        Assertions.assertTrue(this.guard.isBlocked(), "a suspension does not time out");
        Assertions.assertEquals(Optional.empty(), this.guard.tryAcquire());
    }

    @Test
    @DisplayName("a limit of one suspends on the first failure")
    void limitOneSuspendsOnTheFirstFailure() {
        DiscordBotGuard strict = new DiscordBotGuard(BACKOFF, 1, false, this.clock);

        Assertions.assertEquals(DiscordBotGuard.Transition.SUSPENDED,
                strict.failed(strict.tryAcquire().orElseThrow(), "429"));
    }

    @Test
    @DisplayName("sends already in flight when the guard trips count as one failure, not several")
    void staleFailuresAreIgnored() {
        DiscordBotGuard.Permit first = acquire();
        DiscordBotGuard.Permit second = acquire();
        DiscordBotGuard.Permit third = acquire();

        Assertions.assertEquals(DiscordBotGuard.Transition.BACKED_OFF, this.guard.failed(first, "429"));
        Assertions.assertEquals(DiscordBotGuard.Transition.NONE, this.guard.failed(second, "429"));
        Assertions.assertEquals(DiscordBotGuard.Transition.NONE, this.guard.failed(third, "429"));

        Assertions.assertEquals(1, this.guard.status().consecutiveFailures());
        Assertions.assertEquals(DiscordBotGuard.Phase.BACKING_OFF, this.guard.status().phase());
    }

    @Test
    @DisplayName("a send that started before the trip and then succeeded does not end the backoff")
    void staleSuccessDoesNotReset() {
        DiscordBotGuard.Permit early = acquire();
        this.guard.failed(acquire(), "429");

        this.guard.succeeded(early);

        Assertions.assertEquals(DiscordBotGuard.Phase.BACKING_OFF, this.guard.status().phase());
        Assertions.assertEquals(1, this.guard.status().consecutiveFailures());
    }

    @Test
    @DisplayName("a probe released without reaching Discord lets the next send probe")
    void aReleasedProbeReopensProbing() {
        this.guard.failed(acquire(), "429");
        pastTheBackoff();

        this.guard.released(acquire());

        Assertions.assertFalse(this.guard.isBlocked());
        Assertions.assertTrue(acquire().probe());
        Assertions.assertEquals(1, this.guard.status().consecutiveFailures(), "a release is not a failure");
    }

    @Test
    @DisplayName("releasing an active permit changes nothing")
    void releasingAnActivePermitIsHarmless() {
        this.guard.released(acquire());

        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
        Assertions.assertFalse(this.guard.isBlocked());
    }

    @Test
    @DisplayName("enable lifts a suspension, clears the count and outdates permits issued before it")
    void reenableClearsEverything() {
        DiscordBotGuard.Permit beforeEverything = acquire();
        this.guard.failed(acquire(), "429");
        pastTheBackoff();
        this.guard.failed(acquire(), "429");

        Assertions.assertTrue(this.guard.reenable());

        DiscordBotGuard.Status status = this.guard.status();
        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, status.phase());
        Assertions.assertEquals(0, status.consecutiveFailures());
        Assertions.assertNull(status.suspendedAt());
        Assertions.assertFalse(this.guard.isBlocked());
        Assertions.assertEquals(DiscordBotGuard.Transition.NONE, this.guard.failed(beforeEverything, "late"));
        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
    }

    @Test
    @DisplayName("enable also ends a backoff early")
    void reenableEndsABackoff() {
        this.guard.failed(acquire(), "429");

        Assertions.assertTrue(this.guard.reenable());
        Assertions.assertFalse(this.guard.isBlocked());
    }

    @Test
    @DisplayName("enable on an active guard reports that nothing changed")
    void reenableWhenActiveReportsFalse() {
        Assertions.assertFalse(this.guard.reenable());
    }

    @Test
    @DisplayName("a guard told to start suspended refuses until enabled")
    void startsSuspendedWhenTold() {
        DiscordBotGuard suspended = new DiscordBotGuard(BACKOFF, 2, true, this.clock);

        Assertions.assertTrue(suspended.isBlocked());
        Assertions.assertEquals(Optional.empty(), suspended.tryAcquire());
        Assertions.assertEquals(DiscordBotGuard.Phase.SUSPENDED, suspended.status().phase());
        Assertions.assertNull(suspended.status().suspendedAt(), "when it was suspended is not known");
        Assertions.assertTrue(suspended.reenable());
        Assertions.assertTrue(suspended.tryAcquire().isPresent());
    }
}
