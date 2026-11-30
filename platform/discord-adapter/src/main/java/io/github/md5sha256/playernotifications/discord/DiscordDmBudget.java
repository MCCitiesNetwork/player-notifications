package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Caps how many DMs the bot sends: per recipient per minute, per recipient per hour, and in total per
 * minute, over sliding windows.
 *
 * <p>Bursts of bot DMs, whether aimed at one user or spread across many, are a spam signal to Discord. This
 * caps every path that reaches {@link DiscordDmSink}, including a join backlog, mail from many senders to
 * one recipient, and operator or API fan-out.
 *
 * <p><strong>Non-blocking on purpose.</strong> A refusal returns at once and the sink reports
 * {@code UNREACHABLE}. Waiting for a slot would hold the delivery thread, and because
 * {@code RenderingProcessor} fans out to each medium per player in sequence, it would delay <em>chat</em>
 * for every player queued behind the wait.
 *
 * <p>A slot is spent before the send and is not refunded if the send fails, because a failed send still
 * counts against the bot at Discord. Held in memory, so it is per server and resets on restart. Recipients
 * whose windows have emptied are swept out once a minute, so memory follows recent traffic.
 */
public final class DiscordDmBudget {

    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);

    private final int perRecipientPerMinute;
    private final int perRecipientPerHour;
    private final int globalPerMinute;
    private final Clock clock;

    /** Send times over the last minute, across every recipient. */
    private final Deque<Instant> global = new ArrayDeque<>();
    /** Send times over the last hour, per recipient. */
    private final Map<Long, Deque<Instant>> byRecipient = new HashMap<>();
    private Instant nextSweep;

    public DiscordDmBudget(int perRecipientPerMinute, int perRecipientPerHour, int globalPerMinute,
                           @NotNull Clock clock) {
        this.perRecipientPerMinute = perRecipientPerMinute;
        this.perRecipientPerHour = perRecipientPerHour;
        this.globalPerMinute = globalPerMinute;
        this.clock = clock;
        this.nextSweep = clock.instant().plus(MINUTE);
    }

    /**
     * Spends one DM to {@code discordId} if every limit allows it.
     *
     * @return {@code false}, spending nothing, when any limit is reached
     */
    public synchronized boolean tryAcquire(long discordId) {
        Instant now = this.clock.instant();
        sweepIfDue(now);

        prune(this.global, now.minus(MINUTE));
        if (this.global.size() >= this.globalPerMinute) {
            return false;
        }

        Deque<Instant> sent = this.byRecipient.get(discordId);
        if (sent != null) {
            prune(sent, now.minus(HOUR));
            if (sent.size() >= this.perRecipientPerHour || countAfter(sent, now.minus(MINUTE))
                    >= this.perRecipientPerMinute) {
                return false;
            }
        } else {
            sent = new ArrayDeque<>();
            this.byRecipient.put(discordId, sent);
        }

        sent.addLast(now);
        this.global.addLast(now);
        return true;
    }

    /** Visible for testing: how many recipients are currently tracked. */
    synchronized int trackedRecipients() {
        return this.byRecipient.size();
    }

    private void sweepIfDue(@NotNull Instant now) {
        if (now.isBefore(this.nextSweep)) {
            return;
        }
        this.nextSweep = now.plus(MINUTE);
        Instant cutoff = now.minus(HOUR);
        Iterator<Deque<Instant>> iterator = this.byRecipient.values().iterator();
        while (iterator.hasNext()) {
            Deque<Instant> sent = iterator.next();
            prune(sent, cutoff);
            if (sent.isEmpty()) {
                iterator.remove();
            }
        }
    }

    /** Drops entries at or before {@code cutoff}; entries are in send order, oldest first. */
    private static void prune(@NotNull Deque<Instant> sent, @NotNull Instant cutoff) {
        while (!sent.isEmpty() && !sent.peekFirst().isAfter(cutoff)) {
            sent.pollFirst();
        }
    }

    private static int countAfter(@NotNull Deque<Instant> sent, @NotNull Instant cutoff) {
        int count = 0;
        Iterator<Instant> newestFirst = sent.descendingIterator();
        while (newestFirst.hasNext() && newestFirst.next().isAfter(cutoff)) {
            count++;
        }
        return count;
    }
}
