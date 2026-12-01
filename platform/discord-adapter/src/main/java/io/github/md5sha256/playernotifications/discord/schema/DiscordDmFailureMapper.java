package io.github.md5sha256.playernotifications.discord.schema;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;

/**
 * Base mapper for the {@code DiscordDmFailure} table. SQL annotations are supplied by database-specific
 * sub-interfaces.
 */
public interface DiscordDmFailureMapper {

    /** The user's row, or {@code null} if nothing is recorded. */
    @Nullable DiscordDmFailureEntity selectByDiscordId(long discordId);

    /** Inserts a first failure, or adds one to an existing row. */
    int upsertFailure(long discordId, @NotNull Instant now);

    /**
     * Pauses the user if their count has reached {@code limit} and they are not already paused.
     *
     * @return the number of rows paused by this call
     */
    int pauseIfReached(long discordId, int limit, @NotNull Instant now);

    /** Unpauses the user and sets their count one short of {@code limit}. */
    int resume(long discordId, int limit);

    /** Forgets the user's failures. */
    int deleteByDiscordId(long discordId);
}
