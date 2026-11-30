package io.github.md5sha256.playernotifications.discord.schema;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;

/**
 * One row of {@code DiscordDmFailure}.
 *
 * @param pausedAt when DMs to this user were paused, or {@code null} while they are still being tried
 */
public record DiscordDmFailureEntity(long discordId,
                                     int consecutiveFailures,
                                     @NotNull Instant lastFailureAt,
                                     @Nullable Instant pausedAt) {
}
