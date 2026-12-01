package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * A bot-wide circuit breaker over Discord DMs: once Discord itself starts refusing the bot (rate limits, a
 * quarantined or flagged application, errors, no answer), every DM stops — not just DMs to one user.
 *
 * <p>The first counted failure <em>backs off</em> all sends for a fixed time. After it, a single
 * <em>probe</em> send is let through while everyone else keeps waiting: success reactivates the bot, and
 * failure counts as the next failure in a row. The {@code failureLimit}-th failure in a row
 * <em>suspends</em> the bot, and only {@link #reenable()} — an operator — lifts that. Retrying into a
 * refusal is exactly what Discord escalates against, so the guard errs towards stopping.
 *
 * <p><strong>Generations.</strong> Every permit carries the generation it was issued in, and every trip and
 * every {@link #reenable()} starts a new one; outcomes of permits from an older generation are ignored.
 * Without this, ten DMs in flight when Discord started refusing would be ten failures "in a row" and
 * suspend the bot at once, and a slow success from before the trip would end a backoff early.
 *
 * <p>In memory and per server. The suspension's persistence is {@link DiscordBotControl}'s job; this class
 * only takes {@code startSuspended}. Thread-safe: deliveries run concurrently on the host's async threads.
 */
public final class DiscordBotGuard {

    public enum Phase {
        /** Sends are allowed. */
        ACTIVE,
        /** Every send is refused until the backoff ends; the next send after that is the probe. */
        BACKING_OFF,
        /** One send is in flight to test whether Discord accepts the bot again; the rest wait for it. */
        PROBING,
        /** Every send is refused until an operator re-enables the bot. */
        SUSPENDED
    }

    /** What a {@link #failed} call did to the guard. */
    public enum Transition {
        /** Nothing: the failure was from an older generation. */
        NONE,
        /** The guard started (or restarted) a backoff. */
        BACKED_OFF,
        /** The guard suspended the bot. */
        SUSPENDED
    }

    /** Leave to make one send, handed back through exactly one of succeeded / failed / released. */
    public record Permit(long generation, boolean probe) {
    }

    /**
     * @param backoffEndsAt when the current backoff ends; {@code null} unless backing off or probing
     * @param suspendedAt   when the bot was suspended; {@code null} if it is not, or if it started suspended
     * @param lastFailure   Discord's reason for the most recent counted failure, or {@code null}
     */
    public record Status(@NotNull Phase phase, int consecutiveFailures, int failureLimit,
                         @Nullable Instant backoffEndsAt, @Nullable Instant suspendedAt,
                         @Nullable String lastFailure) {
    }

    private final Duration backoff;
    private final int failureLimit;
    private final Clock clock;

    private Phase phase;
    private int consecutiveFailures;
    private long generation;
    private Instant backoffEndsAt;
    private Instant suspendedAt;
    private String lastFailure;

    /**
     * @param failureLimit   the failure in a row that suspends; {@code 1} suspends on the first
     * @param startSuspended whether to start suspended, as {@code deliveries-suspended} says
     */
    public DiscordBotGuard(@NotNull Duration backoff, int failureLimit, boolean startSuspended,
                           @NotNull Clock clock) {
        this.backoff = backoff;
        this.failureLimit = failureLimit;
        this.clock = clock;
        this.phase = startSuspended ? Phase.SUSPENDED : Phase.ACTIVE;
    }

    /**
     * Whether a send would be refused right now. A cheap pre-check so a refused delivery costs no account
     * lookup, database read or budget; {@link #tryAcquire()} remains the authority.
     */
    public synchronized boolean isBlocked() {
        return switch (this.phase) {
            case ACTIVE -> false;
            case BACKING_OFF -> backoffRunning();
            case PROBING, SUSPENDED -> true;
        };
    }

    /** A permit to send now, or empty when the guard refuses. */
    public synchronized @NotNull Optional<Permit> tryAcquire() {
        return switch (this.phase) {
            case ACTIVE -> Optional.of(new Permit(this.generation, false));
            case BACKING_OFF -> {
                if (backoffRunning()) {
                    yield Optional.empty();
                }
                this.phase = Phase.PROBING;
                yield Optional.of(new Permit(this.generation, true));
            }
            case PROBING, SUSPENDED -> Optional.empty();
        };
    }

    /** The send reached Discord and was accepted. */
    public synchronized void succeeded(@NotNull Permit permit) {
        if (permit.generation() != this.generation) {
            return;
        }
        if (permit.probe() && this.phase == Phase.PROBING) {
            this.phase = Phase.ACTIVE;
            this.backoffEndsAt = null;
        }
        this.consecutiveFailures = 0;
    }

    /** The send reached Discord, or tried to, and Discord refused the bot. */
    public synchronized @NotNull Transition failed(@NotNull Permit permit, @NotNull String reason) {
        if (permit.generation() != this.generation || this.phase == Phase.SUSPENDED) {
            return Transition.NONE;
        }
        this.generation++;
        this.consecutiveFailures++;
        this.lastFailure = reason;
        if (this.consecutiveFailures >= this.failureLimit) {
            this.phase = Phase.SUSPENDED;
            this.suspendedAt = this.clock.instant();
            this.backoffEndsAt = null;
            return Transition.SUSPENDED;
        }
        this.phase = Phase.BACKING_OFF;
        this.backoffEndsAt = this.clock.instant().plus(this.backoff);
        return Transition.BACKED_OFF;
    }

    /** The permit was taken but nothing reached Discord: a released probe lets the next send probe. */
    public synchronized void released(@NotNull Permit permit) {
        if (permit.generation() == this.generation && permit.probe() && this.phase == Phase.PROBING) {
            // backoffEndsAt is already in the past, so the next tryAcquire probes.
            this.phase = Phase.BACKING_OFF;
        }
    }

    /**
     * The operator's {@code enable}: back to {@link Phase#ACTIVE} with a clean count, outdating every
     * permit issued before it.
     *
     * @return whether the guard was refusing anything before
     */
    public synchronized boolean reenable() {
        boolean changed = this.phase != Phase.ACTIVE;
        this.phase = Phase.ACTIVE;
        this.generation++;
        this.consecutiveFailures = 0;
        this.backoffEndsAt = null;
        this.suspendedAt = null;
        this.lastFailure = null;
        return changed;
    }

    public synchronized @NotNull Status status() {
        return new Status(this.phase, this.consecutiveFailures, this.failureLimit, this.backoffEndsAt,
                this.suspendedAt, this.lastFailure);
    }

    private boolean backoffRunning() {
        return this.clock.instant().isBefore(this.backoffEndsAt);
    }
}
