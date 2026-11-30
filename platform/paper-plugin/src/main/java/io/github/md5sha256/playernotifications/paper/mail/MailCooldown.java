package io.github.md5sha256.playernotifications.paper.mail;

import org.jetbrains.annotations.NotNull;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The minimum gap between two mails from one sender, from {@code mail-send-cooldown-seconds}.
 *
 * <p>Exists because every accepted mail fans an arrival notice out to the recipient's media, Discord DM
 * included: with no gap, one player could make the server's Discord bot DM a victim hundreds of times a
 * minute, which is what gets a bot quarantined for spam. Per <em>sender</em> rather than per recipient: the
 * recipient side is capped by the Discord adapter's DM budget, and a sender limit is the one that also
 * curbs chat spam.
 *
 * <p>One instance is owned by the plugin and shared by {@code /mail send} in game and from Discord, so a
 * sender has a single cooldown whichever way they send. Only <em>accepted</em> sends start it, and a
 * refused attempt does not restart it. {@link MailSender#SERVER_SENDER} — the console — is never held up.
 *
 * <p>Thread-safe: in-game sends are checked on an async task and Discord sends on a JDA-dispatched one.
 */
public final class MailCooldown {

    /** {@code mail-send-cooldown-seconds} when the key is absent or negative. */
    public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(15);

    /** Past this many tracked senders, entries whose cooldown has elapsed are dropped. */
    private static final int SWEEP_THRESHOLD = 1024;

    private final Map<UUID, Instant> lastAccepted = new ConcurrentHashMap<>();
    private final Clock clock;
    private volatile Duration cooldown;

    public MailCooldown(@NotNull Duration cooldown, @NotNull Clock clock) {
        this.cooldown = cooldown;
        this.clock = clock;
    }

    /**
     * Records a send from {@code sender} if their cooldown has elapsed.
     *
     * @return {@link Duration#ZERO} when the send may go ahead (and has been recorded), otherwise how long
     * the sender must still wait — in which case nothing is recorded
     */
    public @NotNull Duration tryAcquire(@NotNull UUID sender) {
        Duration current = this.cooldown;
        if (current.isZero() || MailSender.SERVER_SENDER.equals(sender)) {
            return Duration.ZERO;
        }
        Instant now = this.clock.instant();
        if (this.lastAccepted.size() > SWEEP_THRESHOLD) {
            this.lastAccepted.values().removeIf(at -> !at.plus(current).isAfter(now));
        }

        Duration[] remaining = {Duration.ZERO};
        this.lastAccepted.compute(sender, (key, previous) -> {
            if (previous != null) {
                Instant readyAt = previous.plus(current);
                if (readyAt.isAfter(now)) {
                    remaining[0] = Duration.between(now, readyAt);
                    return previous;
                }
            }
            return now;
        });
        return remaining[0];
    }

    /** Applies a reloaded {@code mail-send-cooldown-seconds}; takes effect on the next check. */
    public void setCooldown(@NotNull Duration cooldown) {
        this.cooldown = cooldown;
    }

    /** Whole seconds for a player-facing "try again in", rounded up so it never reads "0 seconds". */
    public static long secondsRoundedUp(@NotNull Duration remaining) {
        long seconds = remaining.getSeconds();
        return remaining.getNano() > 0 ? seconds + 1 : seconds;
    }
}
