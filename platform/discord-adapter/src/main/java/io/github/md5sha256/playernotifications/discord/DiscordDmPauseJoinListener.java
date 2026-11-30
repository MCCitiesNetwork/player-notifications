package io.github.md5sha256.playernotifications.discord;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Reminds a joining player that the bot has paused their Discord DMs, and how to resume them.
 *
 * <p>Without it a pause is invisible: notifications set to Discord simply stop arriving. It holds no
 * logic of its own — {@link DiscordDmPauseControl#pausedNotice} decides — because a Bukkit listener cannot
 * be exercised without a server. Registered only where {@code /notifications link discord resume} exists.
 */
public final class DiscordDmPauseJoinListener implements Listener {

    private final DiscordDmPauseControl pauses;
    private final Executor asyncExecutor;
    private final Logger logger;

    public DiscordDmPauseJoinListener(@NotNull DiscordDmPauseControl pauses,
                                      @NotNull Executor asyncExecutor,
                                      @NotNull Logger logger) {
        this.pauses = pauses;
        this.asyncExecutor = asyncExecutor;
        this.logger = logger;
    }

    /** Off the main thread: the check is a link lookup plus a database read. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(@NotNull PlayerJoinEvent event) {
        Player player = event.getPlayer();
        this.asyncExecutor.execute(() -> {
            try {
                this.pauses.pausedNotice(player.getUniqueId()).ifPresent(player::sendMessage);
            } catch (RuntimeException exception) {
                // A reminder must never surface as an error on join.
                this.logger.log(Level.FINE, "Could not check paused Discord DMs for " + player.getName(),
                        exception);
            }
        });
    }
}
