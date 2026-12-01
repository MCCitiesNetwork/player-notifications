package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.Map;

/**
 * An in-memory {@link DiscordDmFailureStore} with the database store's semantics, for tests that are about
 * the callers rather than the SQL. Set {@link #failNext} to make the next call throw.
 */
final class FakeDiscordDmFailureStore implements DiscordDmFailureStore {

    private final Map<Long, DmFailureState> states = new HashMap<>();

    /** When set, the next call throws and clears it, standing in for a database outage. */
    boolean failNext;

    /** Seeds a state directly. */
    void put(long discordId, @NotNull DmFailureState state) {
        this.states.put(discordId, state);
    }

    @Override
    public @NotNull DmFailureState state(long discordId) {
        maybeFail();
        return this.states.getOrDefault(discordId, DmFailureState.CLEAN);
    }

    @Override
    public @NotNull DmFailureState recordFailure(long discordId, int limit) {
        maybeFail();
        DmFailureState current = this.states.getOrDefault(discordId, DmFailureState.CLEAN);
        int count = current.consecutiveFailures() + 1;
        DmFailureState next = new DmFailureState(count, current.paused() || count >= limit);
        this.states.put(discordId, next);
        return next;
    }

    @Override
    public void reset(long discordId) {
        maybeFail();
        this.states.remove(discordId);
    }

    @Override
    public boolean resume(long discordId, int limit) {
        maybeFail();
        if (!this.states.containsKey(discordId)) {
            return false;
        }
        this.states.put(discordId, new DmFailureState(Math.max(limit - 1, 0), false));
        return true;
    }

    private void maybeFail() {
        if (this.failNext) {
            this.failNext = false;
            throw new IllegalStateException("database unavailable");
        }
    }
}
