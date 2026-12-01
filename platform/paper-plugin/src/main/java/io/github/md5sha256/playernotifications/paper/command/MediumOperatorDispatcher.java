package io.github.md5sha256.playernotifications.paper.command;

import com.minecraftcitiesnetwork.pluginInfrastructure.configurate.MessageContainer;
import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import io.github.md5sha256.playernotifications.api.render.NotificationSink;
import io.github.md5sha256.playernotifications.paper.localisation.MessageKeys;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Everything {@code /notifications <medium> status|enable} does apart from the Brigadier node: finding the
 * medium's sink, asking it for its {@linkplain NotificationSink#operatorStatus status} or to
 * {@linkplain NotificationSink#reenable re-enable}, and turning "no such medium", "this medium never stops
 * itself" and "that sink threw" into replies.
 *
 * <p>The operator's counterpart to {@link MediumResumeDispatcher}: that one lifts a stop on one player, this
 * one a stop on everyone. It touches no Bukkit type and sends nothing; the caller owns the sender and the
 * threading, and must call off the main thread, because a sink's answer may block.
 */
public final class MediumOperatorDispatcher {

    private final MessageContainer messages;
    private final NotificationSinkRegistry sinks;
    private final Logger logger;

    public MediumOperatorDispatcher(@NotNull MessageContainer messages, @NotNull NotificationSinkRegistry sinks,
                                    @NotNull Logger logger) {
        this.messages = messages;
        this.sinks = sinks;
        this.logger = logger;
    }

    /** The reply to {@code /notifications <medium> status}. */
    public @NotNull Component status(@NotNull String mediumKey) {
        return dispatch(mediumKey, "report the status of", NotificationSink::operatorStatus);
    }

    /** The reply to {@code /notifications <medium> enable}. */
    public @NotNull Component reenable(@NotNull String mediumKey) {
        return dispatch(mediumKey, "re-enable", NotificationSink::reenable);
    }

    private @NotNull Component dispatch(@NotNull String mediumKey, @NotNull String action,
                                        @NotNull Function<NotificationSink, Optional<Component>> call) {
        Optional<NotificationSink> sink = this.sinks.getSink(mediumKey);
        if (sink.isEmpty()) {
            return this.messages.messageFor(MessageKeys.NOTIFICATIONS_MEDIUM_NOT_INSTALLED,
                    MessageContainer.value("medium", mediumKey));
        }
        try {
            return call.apply(sink.get()).orElseGet(() -> this.messages.messageFor(
                    MessageKeys.NOTIFICATIONS_OPERATOR_UNSUPPORTED,
                    MessageContainer.markup("name", sink.get().displayName())));
        } catch (RuntimeException exception) {
            // A module's bug must not reach the operator as a Brigadier stack trace.
            this.logger.log(Level.WARNING, "Sink '" + mediumKey + "' failed to " + action + " itself", exception);
            return this.messages.messageFor(MessageKeys.COMMON_ERROR);
        }
    }
}
