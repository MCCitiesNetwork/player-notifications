package io.github.md5sha256.playernotifications.discord.schema;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;

/**
 * MariaDB-specific MyBatis mapper for the {@code DiscordDmFailure} table.
 *
 * @see DiscordDmFailureEntity
 */
public interface MariaDiscordDmFailureMapper extends DiscordDmFailureMapper {

    @Override
    @Select("""
            SELECT discordId, consecutiveFailures, lastFailureAt, pausedAt
            FROM DiscordDmFailure
            WHERE discordId = #{discordId}
            """)
    @ConstructorArgs({
            @Arg(column = "discordId", javaType = long.class),
            @Arg(column = "consecutiveFailures", javaType = int.class),
            @Arg(column = "lastFailureAt", javaType = Instant.class),
            @Arg(column = "pausedAt", javaType = Instant.class)
    })
    @Nullable DiscordDmFailureEntity selectByDiscordId(@Param("discordId") long discordId);

    @Override
    @Insert("""
            INSERT INTO DiscordDmFailure (discordId, consecutiveFailures, lastFailureAt, pausedAt)
            VALUES (#{discordId}, 1, #{now}, NULL)
            ON DUPLICATE KEY UPDATE consecutiveFailures = consecutiveFailures + 1, lastFailureAt = #{now}
            """)
    int upsertFailure(@Param("discordId") long discordId, @Param("now") @NotNull Instant now);

    @Override
    @Update("""
            UPDATE DiscordDmFailure
            SET pausedAt = #{now}
            WHERE discordId = #{discordId} AND pausedAt IS NULL AND consecutiveFailures >= #{limit}
            """)
    int pauseIfReached(@Param("discordId") long discordId,
                    @Param("limit") int limit,
                    @Param("now") @NotNull Instant now);

    @Override
    @Update("""
            UPDATE DiscordDmFailure
            SET pausedAt = NULL, consecutiveFailures = GREATEST(#{limit} - 1, 0)
            WHERE discordId = #{discordId}
            """)
    int resume(@Param("discordId") long discordId, @Param("limit") int limit);

    @Override
    @Delete("""
            DELETE FROM DiscordDmFailure
            WHERE discordId = #{discordId}
            """)
    int deleteByDiscordId(@Param("discordId") long discordId);
}
