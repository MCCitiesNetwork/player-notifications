package io.github.md5sha256.playernotifications.paper.mail;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

class MailCooldownTest {

    private static final UUID ALEX = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final UUID STEVE = UUID.fromString("00000000-0000-0000-0000-0000000000bb");

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {

        private Instant now = Instant.parse("2026-11-30T12:00:00Z");

        void advance(Duration amount) {
            this.now = this.now.plus(amount);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now;
        }
    }

    private MutableClock clock;

    @BeforeEach
    void setUp() {
        this.clock = new MutableClock();
    }

    @Test
    @DisplayName("the first send is allowed and a second within the cooldown is told how long to wait")
    void firstSendIsAllowedAndTheSecondWaits() {
        MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), this.clock);

        Assertions.assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
        this.clock.advance(Duration.ofSeconds(4));
        Assertions.assertEquals(Duration.ofSeconds(11), cooldown.tryAcquire(ALEX));
    }

    @Test
    @DisplayName("a refused send does not restart the cooldown")
    void aRefusalDoesNotRestartTheCooldown() {
        MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), this.clock);
        cooldown.tryAcquire(ALEX);
        this.clock.advance(Duration.ofSeconds(10));
        cooldown.tryAcquire(ALEX);
        this.clock.advance(Duration.ofSeconds(5));

        Assertions.assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
    }

    @Test
    @DisplayName("one sender's cooldown does not hold up another")
    void sendersAreIndependent() {
        MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), this.clock);
        cooldown.tryAcquire(ALEX);

        Assertions.assertEquals(Duration.ZERO, cooldown.tryAcquire(STEVE));
    }

    @Test
    @DisplayName("the console is never held up")
    void theConsoleIsExempt() {
        MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), this.clock);
        cooldown.tryAcquire(MailSender.SERVER_SENDER);

        Assertions.assertEquals(Duration.ZERO, cooldown.tryAcquire(MailSender.SERVER_SENDER));
    }

    @Test
    @DisplayName("a zero cooldown turns it off")
    void zeroDisablesIt() {
        MailCooldown cooldown = new MailCooldown(Duration.ZERO, this.clock);
        cooldown.tryAcquire(ALEX);

        Assertions.assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
    }

    @Test
    @DisplayName("a reloaded, shorter cooldown applies to the next check")
    void aReloadedShorterCooldownAppliesToTheNextCheck() {
        MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(60), this.clock);
        cooldown.tryAcquire(ALEX);
        cooldown.setCooldown(Duration.ofSeconds(5));
        this.clock.advance(Duration.ofSeconds(6));

        Assertions.assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
    }

    @Test
    @DisplayName("remaining time is shown in whole seconds, rounded up")
    void remainingSecondsRoundUp() {
        Assertions.assertEquals(1, MailCooldown.secondsRoundedUp(Duration.ofMillis(200)));
        Assertions.assertEquals(11, MailCooldown.secondsRoundedUp(Duration.ofMillis(10_001)));
        Assertions.assertEquals(11, MailCooldown.secondsRoundedUp(Duration.ofSeconds(11)));
    }
}
