package io.github.md5sha256.playernotifications.discord;

import java.io.IOException;

/**
 * Where the bot-wide suspension is remembered across restarts: {@code deliveries-suspended} in
 * {@code discord.yml}, through {@link YamlLineSuspensionFlag}. An interface so {@link DiscordBotControl}'s
 * tests need no file.
 */
@FunctionalInterface
public interface DiscordSuspensionFlag {

    /** Records whether Discord DMs are suspended. Blocking IO; call off the main thread. */
    void write(boolean suspended) throws IOException;
}
