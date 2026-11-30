package io.github.md5sha256.playernotifications.discord;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

class DiscordDmBudgetTest {

    private static final long A = 1001L;
    private static final long B = 1002L;

    private MutableClock clock;

    @BeforeEach
    void setUp() {
        this.clock = MutableClock.atEpoch();
    }

    @Test
    @DisplayName("one recipient gets at most the per-minute limit, and the window slides")
    void perRecipientMinuteCap() {
        DiscordDmBudget budget = new DiscordDmBudget(2, 10, 100, this.clock);

        Assertions.assertTrue(budget.tryAcquire(A));
        Assertions.assertTrue(budget.tryAcquire(A));
        Assertions.assertFalse(budget.tryAcquire(A));
        Assertions.assertTrue(budget.tryAcquire(B), "another recipient is unaffected");

        this.clock.advance(Duration.ofSeconds(61));
        Assertions.assertTrue(budget.tryAcquire(A));
    }

    @Test
    @DisplayName("one recipient gets at most the per-hour limit, even when spread out")
    void perRecipientHourCap() {
        DiscordDmBudget budget = new DiscordDmBudget(100, 3, 100, this.clock);
        for (int i = 0; i < 3; i++) {
            Assertions.assertTrue(budget.tryAcquire(A));
            this.clock.advance(Duration.ofMinutes(5));
        }

        Assertions.assertFalse(budget.tryAcquire(A));

        // The first send is now more than an hour old.
        this.clock.advance(Duration.ofMinutes(50));
        Assertions.assertTrue(budget.tryAcquire(A));
    }

    @Test
    @DisplayName("the bot as a whole sends at most the global per-minute limit")
    void globalCapAcrossRecipients() {
        DiscordDmBudget budget = new DiscordDmBudget(10, 10, 3, this.clock);

        Assertions.assertTrue(budget.tryAcquire(1));
        Assertions.assertTrue(budget.tryAcquire(2));
        Assertions.assertTrue(budget.tryAcquire(3));
        Assertions.assertFalse(budget.tryAcquire(4));

        this.clock.advance(Duration.ofSeconds(61));
        Assertions.assertTrue(budget.tryAcquire(4));
    }

    @Test
    @DisplayName("a refusal by one limit spends nothing from the other")
    void aRefusalConsumesNothing() {
        DiscordDmBudget budget = new DiscordDmBudget(1, 10, 2, this.clock);
        budget.tryAcquire(A);

        // Refused for A's own limit: must not use up the second global slot.
        Assertions.assertFalse(budget.tryAcquire(A));
        Assertions.assertTrue(budget.tryAcquire(B));
    }

    @Test
    @DisplayName("recipients with nothing left in their window are forgotten")
    void idleRecipientsAreEvicted() {
        DiscordDmBudget budget = new DiscordDmBudget(5, 30, 120, this.clock);
        budget.tryAcquire(A);

        this.clock.advance(Duration.ofMinutes(61));
        budget.tryAcquire(B);

        Assertions.assertEquals(1, budget.trackedRecipients());
    }
}
