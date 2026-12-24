package io.github.md5sha256.playernotifications.discord;

import io.github.md5sha256.playernotifications.api.render.DeliveryResult;
import io.github.md5sha256.playernotifications.api.render.Reachability;
import io.github.md5sha256.playernotifications.api.render.RenderableNotification;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

class DiscordDmSinkTest {

    private static final Logger LOGGER = Logger.getLogger(DiscordDmSinkTest.class.getName());
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
    private static final RenderableNotification NOTIFICATION =
            new RenderableNotification(Component.text("Title"), Component.text("Body"));

    private static final DiscordMessageFactory FACTORY =
            new DiscordMessageFactory(DiscordMessageFormat.EMBED, 0x5865F2);

    private record FixedProvider(Optional<Long> discordId) implements DiscordAccountProvider {

        @Override
        public String providerKey() {
            return "fixed";
        }

        @Override
        public Optional<Long> discordIdFor(UUID playerUuid) {
            return this.discordId;
        }
    }

    /** Records the id it was asked to message and returns a canned outcome. */
    private static final class RecordingMessenger implements DiscordMessenger {

        private final SendOutcome outcome;
        private final RuntimeException failure;
        private Long lastRecipient;
        private int calls;

        private RecordingMessenger(SendOutcome outcome, RuntimeException failure) {
            this.outcome = outcome;
            this.failure = failure;
        }

        static RecordingMessenger returning(SendOutcome outcome) {
            return new RecordingMessenger(outcome, null);
        }

        static RecordingMessenger throwing() {
            return new RecordingMessenger(null, new IllegalStateException("boom"));
        }

        @Override
        public SendOutcome send(long discordUserId, MessageCreateData message) {
            this.calls++;
            this.lastRecipient = discordUserId;
            if (this.failure != null) {
                throw this.failure;
            }
            return this.outcome;
        }
    }

    private static final int FAILURE_LIMIT = 2;

    private static final Duration BOT_BACKOFF = Duration.ofMinutes(5);

    private FakeDiscordDmFailureStore failures;
    private List<UUID> paused;
    private MutableClock clock;
    private DiscordBotGuard guard;
    private List<Boolean> suspensionWrites;

    @BeforeEach
    void setUp() {
        this.failures = new FakeDiscordDmFailureStore();
        this.paused = new ArrayList<>();
        this.clock = MutableClock.atEpoch();
        this.guard = new DiscordBotGuard(BOT_BACKOFF, 2, false, this.clock);
        this.suspensionWrites = new ArrayList<>();
    }

    private DiscordBotControl botControl() {
        return new DiscordBotControl(this.guard, this.suspensionWrites::add, notice -> {
        }, this.clock, ZoneOffset.UTC, LOGGER);
    }

    /** A budget no test reaches unless it means to. */
    private static DiscordDmBudget roomyBudget() {
        return new DiscordDmBudget(1000, 1000, 1000, Clock.systemUTC());
    }

    private static DiscordAccountProvider linked(long discordId) {
        return new FixedProvider(Optional.of(discordId));
    }

    private DiscordDmSink sink(DiscordAccountProvider accounts, DiscordMessenger messenger) {
        return sink(accounts, messenger, roomyBudget());
    }

    private DiscordDmSink sink(DiscordAccountProvider accounts, DiscordMessenger messenger, DiscordDmBudget budget) {
        return new DiscordDmSink(accounts, FACTORY, messenger, this.failures, budget, FAILURE_LIMIT,
                new DiscordDmPauseControl(accounts, this.failures, FAILURE_LIMIT, LOGGER), this.guard, botControl(),
                this.paused::add, LOGGER);
    }

    @Test
    void mediumKeyIsDiscordDm() {
        Assertions.assertEquals("discord-dm",
                sink(new FixedProvider(Optional.empty()), RecordingMessenger.returning(SendOutcome.DELIVERED))
                        .mediumKey());
    }

    @Test
    void displayNameOverridesTheTitleCasedDefault() {
        // NotificationSink's default would title-case "discord-dm" into "Discord Dm".
        DiscordDmSink sink = sink(new FixedProvider(Optional.empty()),
                RecordingMessenger.returning(SendOutcome.DELIVERED));

        Assertions.assertEquals("Discord DM",
                PlainTextComponentSerializer.plainText().serialize(sink.displayName()));
    }

    @Test
    void descriptionIsNotEmpty() {
        DiscordDmSink sink = sink(new FixedProvider(Optional.empty()),
                RecordingMessenger.returning(SendOutcome.DELIVERED));

        Assertions.assertNotEquals(Component.empty(), sink.description());
    }

    @Test
    void anUnlinkedPlayerIsUnsupportedAndTheMessengerIsNeverCalled() {
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);

        DeliveryResult result =
                sink(new FixedProvider(Optional.empty()), messenger).deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DeliveryResult.UNSUPPORTED, result);
        Assertions.assertEquals(0, messenger.calls);
    }

    @Test
    void aLinkedPlayerIsMessagedAtTheirDiscordId() {
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);

        DeliveryResult result =
                sink(new FixedProvider(Optional.of(4242L)), messenger).deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DeliveryResult.DELIVERED, result);
        Assertions.assertEquals(4242L, messenger.lastRecipient);
    }

    @Test
    void aBotFailureIsUnreachable() {
        RecordingMessenger messenger = RecordingMessenger.returning(new SendOutcome.Failed("429"));

        Assertions.assertEquals(DeliveryResult.UNREACHABLE,
                sink(new FixedProvider(Optional.of(1L)), messenger).deliver(NOTIFICATION, PLAYER));
    }

    @Test
    void aSendThatNeverLeftIsUnreachable() {
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.NOT_SENT);

        Assertions.assertEquals(DeliveryResult.UNREACHABLE,
                sink(new FixedProvider(Optional.of(1L)), messenger).deliver(NOTIFICATION, PLAYER));
    }

    @Test
    void aRecipientRefusalIsUnsupported() {
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.RECIPIENT_REFUSED);

        Assertions.assertEquals(DeliveryResult.UNSUPPORTED,
                sink(new FixedProvider(Optional.of(1L)), messenger).deliver(NOTIFICATION, PLAYER));
    }

    @Test
    void aThrowingMessengerBecomesUnreachableRatherThanPropagating() {
        DeliveryResult result = sink(new FixedProvider(Optional.of(1L)), RecordingMessenger.throwing())
                .deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DeliveryResult.UNREACHABLE, result);
    }

    @Test
    void aThrowingAccountProviderBecomesUnreachable() {
        DiscordAccountProvider exploding = new DiscordAccountProvider() {
            @Override
            public String providerKey() {
                return "exploding";
            }

            @Override
            public Optional<Long> discordIdFor(UUID playerUuid) {
                throw new IllegalStateException("boom");
            }
        };

        Assertions.assertEquals(DeliveryResult.UNREACHABLE,
                sink(exploding, RecordingMessenger.returning(SendOutcome.DELIVERED))
                        .deliver(NOTIFICATION, PLAYER));
    }

    @Test
    void deliveryOnTheMainThreadIsRefusedAsUnreachable() {
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);
        DiscordAccountProvider accounts = new FixedProvider(Optional.of(1L));
        DiscordDmSink sink = new DiscordDmSink(accounts, FACTORY, messenger, this.failures, roomyBudget(),
                FAILURE_LIMIT, new DiscordDmPauseControl(accounts, this.failures, FAILURE_LIMIT, LOGGER),
                this.guard, botControl(), this.paused::add, LOGGER, () -> true);

        Assertions.assertEquals(DeliveryResult.UNREACHABLE, sink.deliver(NOTIFICATION, PLAYER));
        Assertions.assertEquals(0, messenger.calls, "the sink must not block the main thread");
    }

    @Test
    void aPausedUserIsUnsupportedWithoutContactingDiscord() {
        this.failures.put(4242L, new DmFailureState(3, true));
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);

        Assertions.assertEquals(DeliveryResult.UNSUPPORTED,
                sink(linked(4242L), messenger).deliver(NOTIFICATION, PLAYER));
        Assertions.assertEquals(0, messenger.calls);
    }

    @Test
    void theSecondConsecutiveFailurePausesAndNotifiesOnce() {
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.RECIPIENT_REFUSED);
        DiscordDmSink sink = sink(linked(4242L), messenger);

        sink.deliver(NOTIFICATION, PLAYER);
        Assertions.assertTrue(this.paused.isEmpty(), "one failure is short of the limit");
        sink.deliver(NOTIFICATION, PLAYER);

        Assertions.assertTrue(this.failures.state(4242L).paused());
        Assertions.assertEquals(List.of(PLAYER), this.paused);

        sink.deliver(NOTIFICATION, PLAYER);
        Assertions.assertEquals(2, messenger.calls, "a paused user is never sent to again");
        Assertions.assertEquals(List.of(PLAYER), this.paused, "the pause is announced once");
    }

    @Test
    void transientFailuresAreNotCounted() {
        DiscordDmSink sink = sink(linked(4242L), RecordingMessenger.returning(new SendOutcome.Failed("timeout")));

        for (int i = 0; i < 5; i++) {
            sink.deliver(NOTIFICATION, PLAYER);
        }

        Assertions.assertEquals(DmFailureState.CLEAN, this.failures.state(4242L));
    }

    @Test
    void aDeliveryResetsTheCount() {
        this.failures.put(4242L, new DmFailureState(2, false));

        sink(linked(4242L), RecordingMessenger.returning(SendOutcome.DELIVERED)).deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DmFailureState.CLEAN, this.failures.state(4242L));
    }

    @Test
    void anExhaustedBudgetIsUnreachableWithoutSending() {
        DiscordDmBudget tight = new DiscordDmBudget(1, 1, 1, Clock.systemUTC());
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);
        DiscordDmSink sink = sink(linked(4242L), messenger, tight);

        sink.deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DeliveryResult.UNREACHABLE, sink.deliver(NOTIFICATION, PLAYER));
        Assertions.assertEquals(1, messenger.calls);
    }

    @Test
    void aPausedUserDoesNotSpendBudget() {
        this.failures.put(4242L, new DmFailureState(3, true));
        DiscordDmBudget tight = new DiscordDmBudget(1, 1, 1, Clock.systemUTC());
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);

        sink(linked(4242L), messenger, tight).deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DeliveryResult.DELIVERED,
                sink(linked(5353L), messenger, tight).deliver(NOTIFICATION, PLAYER));
    }

    @Test
    void aFailingStoreSendsNothing() {
        this.failures.failNext = true;
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);

        Assertions.assertEquals(DeliveryResult.UNREACHABLE,
                sink(linked(4242L), messenger).deliver(NOTIFICATION, PLAYER));
        Assertions.assertEquals(0, messenger.calls, "sending blind is what this exists to stop");
    }

    @Test
    void theMediumResumesAPausedUser() {
        this.failures.put(4242L, new DmFailureState(3, true));

        Optional<Component> reply = sink(linked(4242L), RecordingMessenger.returning(SendOutcome.DELIVERED))
                .resume(PLAYER);

        Assertions.assertTrue(reply.isPresent(), "the Discord DM medium supports resume");
        Assertions.assertFalse(this.failures.state(4242L).paused());
    }

    /** Counts lookups, so a test can tell that a blocked bot never got as far as resolving the account. */
    private static final class CountingProvider implements DiscordAccountProvider {

        private int lookups;

        @Override
        public String providerKey() {
            return "counting";
        }

        @Override
        public Optional<Long> discordIdFor(UUID playerUuid) {
            this.lookups++;
            return Optional.of(4242L);
        }
    }

    @Test
    void aSuspendedBotSendsNothingAndLooksNothingUp() {
        this.guard = new DiscordBotGuard(BOT_BACKOFF, 2, true, this.clock);
        CountingProvider accounts = new CountingProvider();
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);
        this.failures.failNext = true;

        Assertions.assertEquals(DeliveryResult.UNREACHABLE, sink(accounts, messenger).deliver(NOTIFICATION, PLAYER));
        Assertions.assertEquals(0, messenger.calls);
        Assertions.assertEquals(0, accounts.lookups, "a blocked bot costs no account lookup");
        Assertions.assertTrue(this.failures.failNext, "nor a failure-store read");
    }

    @Test
    void aBotFailureBacksOffTheNextDelivery() {
        RecordingMessenger messenger = RecordingMessenger.returning(new SendOutcome.Failed("429"));
        DiscordDmSink sink = sink(linked(4242L), messenger);

        sink.deliver(NOTIFICATION, PLAYER);
        Assertions.assertEquals(DeliveryResult.UNREACHABLE, sink.deliver(NOTIFICATION, PLAYER));

        Assertions.assertEquals(1, messenger.calls, "nothing is sent while backing off");
        Assertions.assertEquals(DiscordBotGuard.Phase.BACKING_OFF, this.guard.status().phase());
        Assertions.assertEquals(DmFailureState.CLEAN, this.failures.state(4242L), "the user is not blamed");
    }

    @Test
    void theFailedTryAfterTheBackoffSuspendsAndWritesTheFlag() {
        RecordingMessenger messenger = RecordingMessenger.returning(new SendOutcome.Failed("429"));
        DiscordDmSink sink = sink(linked(4242L), messenger);

        sink.deliver(NOTIFICATION, PLAYER);
        this.clock.advance(BOT_BACKOFF.plusSeconds(1));
        sink.deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DiscordBotGuard.Phase.SUSPENDED, this.guard.status().phase());
        Assertions.assertEquals(List.of(true), this.suspensionWrites);
        Assertions.assertEquals(2, messenger.calls);
    }

    @Test
    void aDeliveredTryAfterTheBackoffReactivates() {
        this.guard.failed(this.guard.tryAcquire().orElseThrow(), "429");
        this.clock.advance(BOT_BACKOFF.plusSeconds(1));

        Assertions.assertEquals(DeliveryResult.DELIVERED,
                sink(linked(4242L), RecordingMessenger.returning(SendOutcome.DELIVERED)).deliver(NOTIFICATION, PLAYER));
        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
    }

    @Test
    void aRecipientRefusalDoesNotTripTheGuard() {
        sink(linked(4242L), RecordingMessenger.returning(SendOutcome.RECIPIENT_REFUSED)).deliver(NOTIFICATION, PLAYER);

        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
    }

    @Test
    void aSendThatNeverLeftReleasesTheTry() {
        this.guard.failed(this.guard.tryAcquire().orElseThrow(), "429");
        this.clock.advance(BOT_BACKOFF.plusSeconds(1));

        sink(linked(4242L), RecordingMessenger.returning(SendOutcome.NOT_SENT)).deliver(NOTIFICATION, PLAYER);

        Assertions.assertFalse(this.guard.isBlocked(), "the next delivery may try again");
        Assertions.assertEquals(1, this.guard.status().consecutiveFailures());
    }

    @Test
    void aThrowingMessengerReleasesTheTryRatherThanCountingIt() {
        this.guard.failed(this.guard.tryAcquire().orElseThrow(), "429");
        this.clock.advance(BOT_BACKOFF.plusSeconds(1));

        sink(linked(4242L), RecordingMessenger.throwing()).deliver(NOTIFICATION, PLAYER);

        Assertions.assertFalse(this.guard.isBlocked());
        Assertions.assertEquals(1, this.guard.status().consecutiveFailures());
    }

    @Test
    void aBudgetRefusalReleasesTheTry() {
        DiscordDmBudget tight = new DiscordDmBudget(1, 1, 1, Clock.systemUTC());
        tight.tryAcquire(4242L);
        this.guard.failed(this.guard.tryAcquire().orElseThrow(), "429");
        this.clock.advance(BOT_BACKOFF.plusSeconds(1));
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);

        Assertions.assertEquals(DeliveryResult.UNREACHABLE,
                sink(linked(4242L), messenger, tight).deliver(NOTIFICATION, PLAYER));

        Assertions.assertEquals(0, messenger.calls);
        Assertions.assertFalse(this.guard.isBlocked(), "a refused budget must not leave the bot stuck probing");
    }

    @Test
    void theMediumReportsAndLiftsASuspensionForOperators() {
        this.guard = new DiscordBotGuard(BOT_BACKOFF, 2, true, this.clock);
        DiscordDmSink sink = sink(linked(4242L), RecordingMessenger.returning(SendOutcome.DELIVERED));

        Optional<Component> status = sink.operatorStatus();
        Assertions.assertTrue(status.isPresent(), "the Discord DM medium can stop itself");
        Assertions.assertTrue(PlainTextComponentSerializer.plainText().serialize(status.get()).contains("suspended"));

        Assertions.assertTrue(sink.reenable().isPresent());
        Assertions.assertEquals(DiscordBotGuard.Phase.ACTIVE, this.guard.status().phase());
        Assertions.assertEquals(List.of(false), this.suspensionWrites);
    }

    @Test
    void reachabilityOfALinkedPlayerHasNoSideEffects() {
        DiscordDmBudget tight = new DiscordDmBudget(1, 1, 1, Clock.systemUTC());
        RecordingMessenger messenger = RecordingMessenger.returning(SendOutcome.DELIVERED);
        // One probe is available after a backoff: a check that took the permit would leave none to send with.
        this.guard.failed(this.guard.tryAcquire().orElseThrow(), "429");
        this.clock.advance(BOT_BACKOFF.plusSeconds(1));
        DiscordDmSink sink = sink(linked(4242L), messenger, tight);

        Assertions.assertEquals(Reachability.REACHABLE, sink.reachability(PLAYER));
        Assertions.assertEquals(Reachability.REACHABLE, sink.reachability(PLAYER));
        Assertions.assertEquals(0, messenger.calls);
        Assertions.assertEquals(DmFailureState.CLEAN, this.failures.state(4242L));

        Assertions.assertEquals(DeliveryResult.DELIVERED, sink.deliver(NOTIFICATION, PLAYER));
    }

    @Test
    void reachabilityOfAnUnlinkedPlayerIsUnsupported() {
        Assertions.assertEquals(Reachability.UNSUPPORTED, sink(new FixedProvider(Optional.empty()),
                RecordingMessenger.returning(SendOutcome.DELIVERED)).reachability(PLAYER));
    }

    @Test
    void reachabilityOfAPausedPlayerIsUnsupported() {
        this.failures.put(4242L, new DmFailureState(3, true));

        Assertions.assertEquals(Reachability.UNSUPPORTED, sink(linked(4242L),
                RecordingMessenger.returning(SendOutcome.DELIVERED)).reachability(PLAYER));
    }

    @Test
    void reachabilityWhileTheBotIsSuspendedIsUnreachableAndLooksNothingUp() {
        this.guard = new DiscordBotGuard(BOT_BACKOFF, 2, true, this.clock);
        CountingProvider accounts = new CountingProvider();

        Assertions.assertEquals(Reachability.UNREACHABLE,
                sink(accounts, RecordingMessenger.returning(SendOutcome.DELIVERED)).reachability(PLAYER));
        Assertions.assertEquals(0, accounts.lookups);
    }

    @Test
    void reachabilityWhenTheAccountLookupThrowsIsUnreachable() {
        DiscordAccountProvider exploding = new DiscordAccountProvider() {
            @Override
            public String providerKey() {
                return "exploding";
            }

            @Override
            public Optional<Long> discordIdFor(UUID playerUuid) {
                throw new IllegalStateException("boom");
            }
        };

        Assertions.assertEquals(Reachability.UNREACHABLE,
                sink(exploding, RecordingMessenger.returning(SendOutcome.DELIVERED)).reachability(PLAYER));
    }

    @Test
    void reachabilityWhenTheFailureStoreThrowsIsUnreachable() {
        this.failures.failNext = true;

        Assertions.assertEquals(Reachability.UNREACHABLE, sink(linked(4242L),
                RecordingMessenger.returning(SendOutcome.DELIVERED)).reachability(PLAYER));
    }

    @Test
    void reachabilityOnTheMainThreadIsUnreachableWithoutALookup() {
        CountingProvider accounts = new CountingProvider();
        DiscordDmSink sink = new DiscordDmSink(accounts, FACTORY,
                RecordingMessenger.returning(SendOutcome.DELIVERED), this.failures, roomyBudget(), FAILURE_LIMIT,
                new DiscordDmPauseControl(accounts, this.failures, FAILURE_LIMIT, LOGGER), this.guard,
                botControl(), this.paused::add, LOGGER, () -> true);

        Assertions.assertEquals(Reachability.UNREACHABLE, sink.reachability(PLAYER));
        Assertions.assertEquals(0, accounts.lookups);
    }
}
