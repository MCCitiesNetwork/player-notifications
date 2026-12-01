package io.github.md5sha256.playernotifications.discord;

import io.github.md5sha256.playernotifications.core.database.Database;
import io.github.md5sha256.playernotifications.core.database.SqlSessionWrapper;
import io.github.md5sha256.playernotifications.discord.schema.DiscordDmFailureEntity;
import io.github.md5sha256.playernotifications.discord.schema.DiscordDmFailureMapper;
import io.github.md5sha256.playernotifications.discord.schema.MariaDiscordDmFailureMapper;
import org.apache.ibatis.session.Configuration;
import org.jetbrains.annotations.NotNull;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * {@link DiscordDmFailureStore} over the module's {@code DiscordDmFailure} table.
 *
 * <p>One {@link SqlSessionWrapper} per call, like {@link DatabaseDiscordAccountLinkStore}: each call is a
 * single step of one delivery attempt, and holding a session across the Discord round trip between them
 * would pin a pooled connection for up to the delivery timeout.
 */
public final class DatabaseDiscordDmFailureStore implements DiscordDmFailureStore {

    private final Database database;
    private final Clock clock;

    public DatabaseDiscordDmFailureStore(@NotNull Database database, @NotNull Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    @Override
    public @NotNull DmFailureState state(long discordId) {
        try (SqlSessionWrapper wrapper = this.database.openSession()) {
            return toState(mapper(wrapper).selectByDiscordId(discordId));
        }
    }

    @Override
    public @NotNull DmFailureState recordFailure(long discordId, int limit) {
        try (SqlSessionWrapper wrapper = this.database.openSession()) {
            DiscordDmFailureMapper mapper = mapper(wrapper);
            // Count, pause and read back in one transaction, so the state returned is the one this failure
            // produced. The pause is conditional SQL rather than a decision made here so that two
            // concurrent failures cannot both read "not yet at the limit" and leave the user unpaused.
            Instant now = now();
            mapper.upsertFailure(discordId, now);
            mapper.pauseIfReached(discordId, limit, now);
            DmFailureState state = toState(mapper.selectByDiscordId(discordId));
            wrapper.session().commit();
            return state;
        }
    }

    @Override
    public void reset(long discordId) {
        try (SqlSessionWrapper wrapper = this.database.openSession()) {
            mapper(wrapper).deleteByDiscordId(discordId);
            wrapper.session().commit();
        }
    }

    @Override
    public boolean resume(long discordId, int limit) {
        try (SqlSessionWrapper wrapper = this.database.openSession()) {
            int updated = mapper(wrapper).resume(discordId, limit);
            wrapper.session().commit();
            return updated > 0;
        }
    }

    private static @NotNull DmFailureState toState(DiscordDmFailureEntity row) {
        return row == null
                ? DmFailureState.CLEAN
                : new DmFailureState(row.consecutiveFailures(), row.pausedAt() != null);
    }

    /** Truncated to seconds to match the {@code DATETIME} columns. */
    private @NotNull Instant now() {
        return this.clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    /**
     * Resolves this module's mapper off the host's session, registering it on first use — see
     * {@link DatabaseDiscordAccountLinkStore}'s identical method for why registration is needed and why
     * the {@code hasMapper} guard is required.
     */
    private @NotNull DiscordDmFailureMapper mapper(@NotNull SqlSessionWrapper wrapper) {
        Configuration configuration = wrapper.session().getConfiguration();
        if (!configuration.hasMapper(MariaDiscordDmFailureMapper.class)) {
            configuration.addMapper(MariaDiscordDmFailureMapper.class);
        }
        return wrapper.session().getMapper(MariaDiscordDmFailureMapper.class);
    }
}
