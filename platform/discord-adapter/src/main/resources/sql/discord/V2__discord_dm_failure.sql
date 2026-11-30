-- Discord users the bot could not DM, owned by the Discord adapter module.
--
-- A row records how many DMs in a row Discord refused as undeliverable (CANNOT_SEND_TO_USER or
-- UNKNOWN_USER) and, once that count passes the configured limit, when DMs to that user were paused.
-- Paused users are never contacted again until the player runs /notifications link discord resume.
-- This exists because a bot that keeps failing to DM people is what Discord quarantines as a spammer.
--
-- Keyed by discordId, not playerUuid: Discord is the party refusing, so relinking the same Discord account
-- must not clear a pause, while a newly linked account starts clean. There is deliberately no foreign key
-- to DiscordAccountLink, since a DiscordSRV link resolves an id this table must also cover.
--
-- pausedAt is NULL while the user is still being tried. A delivered DM deletes the row.
--
-- Single statement, for the same reason as V1: DiscordSchemaMigrator splits scripts on semicolons.
CREATE TABLE IF NOT EXISTS DiscordDmFailure
(
    discordId           BIGINT   NOT NULL PRIMARY KEY,
    consecutiveFailures INT      NOT NULL,
    lastFailureAt       DATETIME NOT NULL,
    pausedAt            DATETIME NULL
);
