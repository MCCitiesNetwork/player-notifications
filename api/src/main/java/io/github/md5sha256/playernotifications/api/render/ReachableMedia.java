package io.github.md5sha256.playernotifications.api.render;

import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Which media can reach one player, worked out once and remembered for one delivery pass.
 *
 * <p>A pass dispatches every unread notification separately, but whether a player is online or has linked a
 * Discord account does not usefully change between two of them. Each preferred medium is therefore asked
 * {@link NotificationSink#reachability} once, and each data type's preferences are read once, however long
 * the backlog is.
 *
 * <p>Create one per player per pass and discard it: the answers go stale. Not thread-safe.
 */
public final class ReachableMedia {

    private final UUID player;
    private final NotificationSinkRegistry sinks;
    private final NotificationPreferences preferences;
    private final Logger logger;
    private final Map<String, Set<String>> preferredByType = new HashMap<>();
    private final Map<String, Reachability> reachabilityByMedium = new HashMap<>();
    private boolean warned;

    public ReachableMedia(@NotNull UUID player, @NotNull NotificationSinkRegistry sinks,
                          @NotNull NotificationPreferences preferences, @NotNull Logger logger) {
        this.player = player;
        this.sinks = sinks;
        this.preferences = preferences;
        this.logger = logger;
    }

    /** The player these answers are about. */
    public @NotNull UUID player() {
        return this.player;
    }

    /**
     * The sinks worth attempting for {@code dataType}, by medium: preferred by the player, registered, and
     * {@link Reachability#REACHABLE}. {@link NotificationPreferences#SILENCED_MEDIUM} is dropped.
     */
    public @NotNull Map<String, NotificationSink> forType(@NotNull String dataType) {
        Map<String, NotificationSink> reachable = new LinkedHashMap<>();
        registered(dataType).forEach((medium, sink) -> {
            if (reachability(medium, sink) == Reachability.REACHABLE) {
                reachable.put(medium, sink);
            }
        });
        return reachable;
    }

    /**
     * Drops a medium for the rest of the pass, for every data type: its sink has just answered
     * {@link DeliveryResult#UNSUPPORTED}, so trying the next notification would only be refused again.
     */
    public void markUnsupported(@NotNull String medium) {
        this.reachabilityByMedium.put(medium, Reachability.UNSUPPORTED);
    }

    /**
     * Logs a warning, at most once per pass, when every registered medium the player prefers for
     * {@code dataType} is {@link Reachability#UNSUPPORTED}. Such a player accumulates notifications until
     * they expire, and nothing else would tell an operator. When any medium is only
     * {@link Reachability#UNREACHABLE} it can still deliver later, so there is nothing to report.
     */
    public void warnIfNoneSupported(@NotNull String dataType) {
        if (this.warned) {
            return;
        }
        Map<String, NotificationSink> registered = registered(dataType);
        boolean noneSupported = !registered.isEmpty() && registered.entrySet().stream()
                .allMatch(entry -> reachability(entry.getKey(), entry.getValue()) == Reachability.UNSUPPORTED);
        if (noneSupported) {
            this.warned = true;
            this.logger.warning("No medium can deliver '" + dataType + "' notifications to " + this.player
                    + "; unsupported media: " + registered.keySet() + ". They stay unread until the player "
                    + "links an account, resumes a paused one or chooses another medium.");
        }
    }

    private @NotNull Map<String, NotificationSink> registered(@NotNull String dataType) {
        Map<String, NotificationSink> registered = new LinkedHashMap<>();
        for (String medium : preferred(dataType)) {
            Optional<NotificationSink> sink = this.sinks.getSink(medium);
            if (sink.isEmpty()) {
                // The sink may simply not be installed yet.
                this.logger.fine(() -> "No sink registered for medium '" + medium + "'; skipping");
                continue;
            }
            registered.put(medium, sink.get());
        }
        return registered;
    }

    private @NotNull Set<String> preferred(@NotNull String dataType) {
        return this.preferredByType.computeIfAbsent(dataType, type -> {
            Set<String> media = new LinkedHashSet<>(this.preferences.preferredMedia(this.player, type));
            media.remove(NotificationPreferences.SILENCED_MEDIUM);
            return media;
        });
    }

    private @NotNull Reachability reachability(@NotNull String medium, @NotNull NotificationSink sink) {
        return this.reachabilityByMedium.computeIfAbsent(medium, key -> {
            try {
                return sink.reachability(this.player);
            } catch (RuntimeException e) {
                this.logger.log(Level.WARNING, "Sink '" + medium + "' threw while checking whether it can reach "
                        + this.player + "; treating as UNREACHABLE", e);
                return Reachability.UNREACHABLE;
            }
        });
    }
}
