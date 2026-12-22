package io.github.md5sha256.playernotifications.api.render;

import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import io.github.md5sha256.playernotifications.api.processor.NotificationDisposition;
import io.github.md5sha256.playernotifications.api.processor.NotificationProcessor;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The single, framework-supplied {@link NotificationProcessor} that binds a payload's
 * {@link NotificationRenderer} to whichever media a player prefers, so payload authors never write
 * dispatch logic themselves.
 *
 * <p>{@link #receiveNotification(Object, UUID)}:
 * <ol>
 *     <li>Resolves the media worth attempting through {@link ReachableMedia}: those the target prefers,
 *     minus {@link NotificationPreferences#SILENCED_MEDIUM}, any with no registered sink, and any whose sink
 *     says it cannot reach the target. If none remain, returns {@link NotificationDisposition#RETAIN}
 *     without rendering, leaving the notification unread in the player's inbox — a silence means "do not
 *     interrupt me", not "throw this away".</li>
 *     <li>Renders the payload once into a {@link RenderableNotification}.</li>
 *     <li>Delivers to each of those sinks. One that answers {@link DeliveryResult#UNSUPPORTED} is dropped for
 *     the rest of the pass.</li>
 *     <li>Folds the results: returns {@link NotificationDisposition#MARK_SEEN} if any sink reported
 *     {@link DeliveryResult#DELIVERED}, otherwise {@link NotificationDisposition#RETAIN}.</li>
 *     <li>If at least one sink delivered and another did not, logs which media were dropped so the
 *     partial-delivery limitation is observable: {@link DeliveryResult#UNREACHABLE} at {@code fine}
 *     (expected and transient), {@link DeliveryResult#UNSUPPORTED} at {@code warning} (the sink said it
 *     could reach the player and was then refused). If nothing was delivered,
 *     {@link ReachableMedia#warnIfNoneSupported} reports a player no medium can ever reach.</li>
 * </ol>
 *
 * <p>A sink throwing a {@link RuntimeException} is caught, logged, and treated as
 * {@link DeliveryResult#UNREACHABLE}, so one broken sink cannot abort delivery to the others.
 *
 * @param <T> the payload type this processor accepts
 */
public final class RenderingProcessor<T> implements NotificationProcessor<T> {

    private final NotificationRenderer<T> renderer;
    private final NotificationSinkRegistry sinks;
    private final NotificationPreferences preferences;
    private final String dataType;
    private final Logger logger;

    /**
     * Constructs a processor that resolves preferred media for the given payload's {@code dataType} via
     * {@link NotificationPreferences#preferredMedia(UUID, String)}.
     */
    public RenderingProcessor(@NotNull NotificationRenderer<T> renderer,
                              @NotNull NotificationSinkRegistry sinks,
                              @NotNull NotificationPreferences preferences,
                              @NotNull String dataType,
                              @NotNull Logger logger) {
        this.renderer = renderer;
        this.sinks = sinks;
        this.preferences = preferences;
        this.dataType = dataType;
        this.logger = logger;
    }

    /**
     * Delivers one payload on its own, asking each medium afresh. A caller with several payloads for the same
     * player should share one {@link ReachableMedia} through {@link #receiveNotification(Object,
     * ReachableMedia)} instead.
     */
    @Override
    public @NotNull NotificationDisposition receiveNotification(@NotNull T payload, @NotNull UUID target) {
        return receiveNotification(payload,
                new ReachableMedia(target, this.sinks, this.preferences, this.logger));
    }

    /**
     * Delivers one payload of a pass to {@link ReachableMedia#player()}, reusing what the pass already knows
     * about which media can reach them.
     */
    public @NotNull NotificationDisposition receiveNotification(@NotNull T payload,
                                                                @NotNull ReachableMedia media) {
        UUID target = media.player();
        Map<String, NotificationSink> reachable = media.forType(this.dataType);
        if (reachable.isEmpty()) {
            this.logger.fine(() -> "No medium can reach " + target + " now; leaving notification unread");
            media.warnIfNoneSupported(this.dataType);
            return NotificationDisposition.RETAIN;
        }

        RenderableNotification rendered = this.renderer.render(payload, target);

        Map<String, DeliveryResult> results = new LinkedHashMap<>();
        reachable.forEach((medium, sink) -> {
            DeliveryResult result = deliverSafely(sink, rendered, target);
            if (result == DeliveryResult.UNSUPPORTED) {
                media.markUnsupported(medium);
            }
            results.put(medium, result);
        });

        if (results.containsValue(DeliveryResult.DELIVERED)) {
            logDropped(results);
            return NotificationDisposition.MARK_SEEN;
        }
        media.warnIfNoneSupported(this.dataType);
        return NotificationDisposition.RETAIN;
    }

    @NotNull
    private DeliveryResult deliverSafely(@NotNull NotificationSink sink,
                                         @NotNull RenderableNotification rendered,
                                         @NotNull UUID target) {
        try {
            return sink.deliver(rendered, target);
        } catch (RuntimeException e) {
            this.logger.warning("Sink '" + sink.mediumKey() + "' threw while delivering to " + target
                    + "; treating as UNREACHABLE: " + e.getMessage());
            return DeliveryResult.UNREACHABLE;
        }
    }

    /**
     * When at least one sink delivered and another did not, logs which media were dropped so the
     * partial-delivery limitation (see design doc "Known limitations") is observable.
     */
    private void logDropped(@NotNull Map<String, DeliveryResult> results) {
        for (Map.Entry<String, DeliveryResult> entry : results.entrySet()) {
            switch (entry.getValue()) {
                case DELIVERED -> {
                    // Nothing to log; this is the success case.
                }
                case UNREACHABLE -> this.logger.fine(() -> "Medium '" + entry.getKey()
                        + "' was unreachable while another medium delivered; notification marked seen");
                case UNSUPPORTED -> this.logger.warning("Medium '" + entry.getKey()
                        + "' refused this player while another medium delivered; notification marked seen");
            }
        }
    }
}
