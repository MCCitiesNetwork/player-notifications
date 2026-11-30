package io.github.md5sha256.playernotifications.paper.command;

import com.minecraftcitiesnetwork.pluginInfrastructure.configurate.MessageContainer;
import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import io.github.md5sha256.playernotifications.api.render.NotificationSink;
import io.github.md5sha256.playernotifications.paper.localisation.MessageKeys;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Everything {@code /notifications resume <medium>} does apart from the Brigadier node: finding the
 * medium's sink, asking it to {@linkplain NotificationSink#resume resume}, and turning "no such medium",
 * "this medium never pauses" and "that sink threw" into replies.
 *
 * <p>Split out from {@link NotificationsCommand} so it can be unit tested, as {@link AccountLinkDispatcher}
 * is. It touches no Bukkit type and sends nothing. The caller owns the sender and the threading, and must
 * call off the main thread, because a sink's resume may block.
 *
 * <p>Keyed by medium rather than by link provider because a pause is the medium's own decision: the
 * Discord DM sink pauses a user the bot cannot reach, whichever source linked their account.
 */
public final class MediumResumeDispatcher {

    private final MessageContainer messages;
    private final NotificationSinkRegistry sinks;
    private final Logger logger;

    public MediumResumeDispatcher(@NotNull MessageContainer messages, @NotNull NotificationSinkRegistry sinks,
                                  @NotNull Logger logger) {
        this.messages = messages;
        this.sinks = sinks;
        this.logger = logger;
    }

    /** The reply to {@code /notifications resume <mediumKey>} for {@code playerUuid}. */
    public @NotNull Component dispatch(@NotNull String mediumKey, @NotNull UUID playerUuid) {
        Optional<NotificationSink> sink = this.sinks.getSink(mediumKey);
        if (sink.isEmpty()) {
            return this.messages.messageFor(MessageKeys.NOTIFICATIONS_RESUME_UNKNOWN_MEDIUM,
                    MessageContainer.value("medium", mediumKey));
        }
        try {
            return sink.get().resume(playerUuid).orElseGet(() -> this.messages.messageFor(
                    MessageKeys.NOTIFICATIONS_RESUME_UNSUPPORTED,
                    MessageContainer.markup("name", sink.get().displayName())));
        } catch (RuntimeException exception) {
            // A module's bug must not reach the player as a Brigadier stack trace.
            this.logger.log(Level.WARNING, "Sink '" + mediumKey + "' failed to resume delivery for "
                    + playerUuid, exception);
            return this.messages.messageFor(MessageKeys.COMMON_ERROR);
        }
    }

    /** Tab-completion candidates, read live because modules register sinks after the tree is built. */
    public @NotNull Collection<String> suggestions() {
        return this.sinks.registeredMedia();
    }
}
