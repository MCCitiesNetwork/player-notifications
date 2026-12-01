package io.github.md5sha256.playernotifications.discord;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The operator-facing side of the {@link DiscordBotGuard}: persisting and announcing a suspension, and the
 * replies to {@code /notifications discord status|enable}. Kept apart from the guard so the guard stays a
 * pure, clock-driven state machine.
 *
 * <p>Text is hardcoded, like the rest of this module's: it is not on the host's {@code messages.yml}.
 */
public final class DiscordBotControl {

    /** The operator's command that lifts a backoff or a suspension. */
    public static final String ENABLE_COMMAND = "/notifications discord enable";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z");

    private final DiscordBotGuard guard;
    private final DiscordSuspensionFlag flag;
    private final Consumer<Component> operatorNotice;
    private final Clock clock;
    private final ZoneId zone;
    private final Logger logger;

    /**
     * @param operatorNotice tells online operators the bot was suspended; called on the delivery thread
     * @param zone           the zone suspension times are shown in
     */
    public DiscordBotControl(@NotNull DiscordBotGuard guard, @NotNull DiscordSuspensionFlag flag,
                             @NotNull Consumer<Component> operatorNotice, @NotNull Clock clock,
                             @NotNull ZoneId zone, @NotNull Logger logger) {
        this.guard = guard;
        this.flag = flag;
        this.operatorNotice = operatorNotice;
        this.clock = clock;
        this.zone = zone;
        this.logger = logger;
    }

    /** Reacts to what a counted failure did to the guard. Blocking IO on a suspension; off the main thread. */
    public void handle(@NotNull DiscordBotGuard.Transition transition) {
        DiscordBotGuard.Status status = this.guard.status();
        switch (transition) {
            case NONE -> {
            }
            case BACKED_OFF -> this.logger.warning("Discord refused the bot (" + status.lastFailure()
                    + "); backing off every Discord DM until " + format(status.backoffEndsAt())
                    + ", then trying one. Failure " + status.consecutiveFailures() + " of "
                    + status.failureLimit() + " before DMs are suspended.");
            case SUSPENDED -> suspended(status);
        }
    }

    private void suspended(@NotNull DiscordBotGuard.Status status) {
        try {
            this.flag.write(true);
        } catch (IOException exception) {
            this.logger.log(Level.WARNING, "Could not record the suspension in discord.yml ("
                    + YamlLineSuspensionFlag.KEY + "); it holds until the next restart", exception);
        }
        this.logger.severe("Discord refused the bot " + status.consecutiveFailures() + " times in a row (last: "
                + status.lastFailure() + "). Every Discord DM is suspended until an operator runs "
                + ENABLE_COMMAND + ".");
        try {
            this.operatorNotice.accept(Component.text("Discord DMs are suspended: Discord refused the bot "
                    + status.consecutiveFailures() + " times in a row (" + status.lastFailure() + "). Run "
                    + ENABLE_COMMAND + " once the cause is fixed.", NamedTextColor.RED));
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING, "Failed to tell operators Discord DMs were suspended", exception);
        }
    }

    /** The reply to {@code /notifications discord status}. */
    public @NotNull Component status() {
        DiscordBotGuard.Status status = this.guard.status();
        return switch (status.phase()) {
            case ACTIVE -> Component.text("Discord DMs are on.", NamedTextColor.GREEN);
            case BACKING_OFF -> {
                long left = Math.max(0, Duration.between(this.clock.instant(), status.backoffEndsAt()).toSeconds());
                yield Component.text("Discord DMs are backing off after Discord refused the bot ("
                        + status.lastFailure() + "). "
                        + (left > 0 ? "One DM will be tried in " + left + "s" : "The next DM will be tried")
                        + "; if it fails too, DMs are suspended until " + ENABLE_COMMAND + ".",
                        NamedTextColor.YELLOW);
            }
            case PROBING -> Component.text("Discord DMs are testing whether Discord accepts the bot again (after: "
                    + status.lastFailure() + ").", NamedTextColor.YELLOW);
            case SUSPENDED -> status.suspendedAt() == null
                    ? Component.text("Discord DMs are suspended: " + YamlLineSuspensionFlag.KEY
                            + " is true in discord.yml. Run " + ENABLE_COMMAND + " to turn them back on.",
                            NamedTextColor.RED)
                    : Component.text("Discord DMs are suspended since " + format(status.suspendedAt())
                            + ": Discord refused the bot " + status.consecutiveFailures() + " times in a row (last: "
                            + status.lastFailure() + "). Run " + ENABLE_COMMAND + " to turn them back on.",
                            NamedTextColor.RED);
        };
    }

    /** The reply to {@code /notifications discord enable}. Blocking IO; off the main thread. */
    public @NotNull Component reenable() {
        boolean changed = this.guard.reenable();
        if (changed) {
            this.logger.info("Discord DMs re-enabled by an operator");
        }
        // Written even when nothing changed, so a file left saying true by an earlier failed write is fixed.
        try {
            this.flag.write(false);
        } catch (IOException exception) {
            this.logger.log(Level.WARNING, "Could not clear " + YamlLineSuspensionFlag.KEY + " in discord.yml",
                    exception);
            return Component.text("Discord DMs are back on, but discord.yml could not be updated: set "
                    + YamlLineSuspensionFlag.KEY + ": false there before the next restart, or they will start "
                    + "suspended.", NamedTextColor.YELLOW);
        }
        return changed
                ? Component.text("Discord DMs are back on.", NamedTextColor.GREEN)
                : Component.text("Discord DMs were already on.", NamedTextColor.GREEN);
    }

    private @NotNull String format(@NotNull Instant instant) {
        return TIME.format(instant.atZone(this.zone));
    }
}
