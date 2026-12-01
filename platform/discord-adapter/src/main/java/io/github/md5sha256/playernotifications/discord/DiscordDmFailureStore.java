package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;

/**
 * Per-Discord-user record of DMs Discord refused as undeliverable, and of whether the bot has paused DMs
 * to that user.
 *
 * <p>Keyed by Discord id rather than player: Discord is the party that refuses, so relinking the same
 * Discord account does not clear a pause, while linking a different account starts clean.
 *
 * <p>Every method blocks on JDBC and may throw on a database failure; callers decide what that means.
 */
public interface DiscordDmFailureStore {

    /** The user's state, {@link DmFailureState#CLEAN} when nothing is recorded. */
    @NotNull DmFailureState state(long discordId);

    /**
     * Counts one more undeliverable DM and pauses the user once the count reaches {@code limit} — so the
     * {@code limit}-th failure in a row is the one that pauses — in one transaction.
     *
     * @return the state after recording
     */
    @NotNull DmFailureState recordFailure(long discordId, int limit);

    /** Forgets the user's failures, after a DM got through. */
    void reset(long discordId);

    /**
     * Unpauses the user, leaving the count one short of {@code limit} so that a single further failure
     * pauses them again: a resume buys one attempt, not {@code limit}.
     *
     * @return {@code false} when nothing was recorded for the user
     */
    boolean resume(long discordId, int limit);
}
