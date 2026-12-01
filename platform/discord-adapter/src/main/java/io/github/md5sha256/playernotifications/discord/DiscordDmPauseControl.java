package io.github.md5sha256.playernotifications.discord;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The player's side of a DM pause: lifting it with {@code /notifications resume discord}, through
 * {@link DiscordDmSink#resume}, and the line that tells them it is in force.
 *
 * <p>Separate from {@link DiscordLinkFlow} because pausing is about delivery, not linking. It resolves the
 * Discord id through the whole link chain rather than the embedded store alone, so a player linked only
 * through DiscordSRV can be told about, and lift, a pause too.
 *
 * <p>Blocks on JDBC; callers must be off the main thread. Nothing here throws: a database failure becomes
 * a reply or, for the reminder, silence.
 */
public final class DiscordDmPauseControl {

    /** The command that lifts a pause, named in every reply that mentions one. */
    public static final String RESUME_COMMAND = "/notifications resume discord";

    private final DiscordAccountProvider accounts;
    private final DiscordDmFailureStore failures;
    private final int failureLimit;
    private final Logger logger;

    /**
     * @param failureLimit the configured {@code dm-failure-limit}; a resume leaves the count one short of it, so one
     *                     more failure pauses again
     */
    public DiscordDmPauseControl(@NotNull DiscordAccountProvider accounts, @NotNull DiscordDmFailureStore failures,
                                 int failureLimit, @NotNull Logger logger) {
        this.accounts = accounts;
        this.failures = failures;
        this.failureLimit = failureLimit;
        this.logger = logger;
    }

    /**
     * The reply to {@code /notifications resume discord}. Lifts a pause, leaving one failure of slack,
     * so that a player who resumes without fixing anything costs the bot one more failed DM, not a full
     * {@code dm-failure-limit}.
     */
    public @NotNull Component resume(@NotNull UUID playerUuid) {
        try {
            Optional<Long> discordId = this.accounts.discordIdFor(playerUuid);
            if (discordId.isEmpty()) {
                return Component.text("Your account is not linked to Discord.", NamedTextColor.YELLOW);
            }
            if (!this.failures.state(discordId.get()).paused()) {
                return Component.text("Discord DMs are already on.", NamedTextColor.YELLOW);
            }
            this.failures.resume(discordId.get(), this.failureLimit);
            return Component.text("Discord DMs are back on. If the bot still can't message you — DMs closed, "
                    + "bot blocked, or you've left the server's Discord — they will pause again.",
                    NamedTextColor.GREEN);
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING, "Could not resume Discord DMs for " + playerUuid, exception);
            return Component.text("Could not resume your Discord DMs — try again shortly.", NamedTextColor.RED);
        }
    }

    /**
     * {@link #pausedMessage()} when the player's linked Discord account is paused, otherwise empty —
     * including on a database failure, which is logged: a reminder is not worth an error.
     */
    public @NotNull Optional<Component> pausedNotice(@NotNull UUID playerUuid) {
        try {
            Optional<Long> discordId = this.accounts.discordIdFor(playerUuid);
            if (discordId.isPresent() && this.failures.state(discordId.get()).paused()) {
                return Optional.of(pausedMessage());
            }
            return Optional.empty();
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING, "Could not check paused Discord DMs for " + playerUuid, exception);
            return Optional.empty();
        }
    }

    /** The line telling a player their Discord DMs are paused and how to lift it. */
    public static @NotNull Component pausedMessage() {
        return Component.text()
                .append(Component.text("The bot couldn't DM your Discord account, so Discord DMs are paused. "
                        + "Fix it, then run ", NamedTextColor.YELLOW))
                .append(Component.text(RESUME_COMMAND, NamedTextColor.AQUA))
                .append(Component.text(".", NamedTextColor.YELLOW))
                .build();
    }
}
