package io.github.md5sha256.playernotifications.paper.command;

import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import io.github.md5sha256.playernotifications.api.render.DeliveryResult;
import io.github.md5sha256.playernotifications.api.render.NotificationSink;
import io.github.md5sha256.playernotifications.api.render.RenderableNotification;
import io.github.md5sha256.playernotifications.paper.localisation.TestMessages;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

class MediumResumeDispatcherTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final Logger LOGGER = Logger.getLogger(MediumResumeDispatcherTest.class.getName());

    static {
        // The throwing-sink test provokes a logged warning on purpose.
        LOGGER.setLevel(Level.OFF);
    }

    /** A medium that never pauses, so it keeps the interface's default resume. */
    private record PlainSink(String mediumKey) implements NotificationSink {

        @Override
        public @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification, @NotNull UUID target) {
            return DeliveryResult.DELIVERED;
        }
    }

    /** A medium that pauses, and records who resumed it. */
    private static final class PausingSink implements NotificationSink {

        private UUID resumedFor;

        @Override
        public @NotNull String mediumKey() {
            return "pager";
        }

        @Override
        public @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification, @NotNull UUID target) {
            return DeliveryResult.DELIVERED;
        }

        @Override
        public @NotNull Optional<Component> resume(@NotNull UUID playerUuid) {
            this.resumedFor = playerUuid;
            return Optional.of(Component.text("resumed"));
        }
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static MediumResumeDispatcher dispatcherWith(NotificationSink... sinks) {
        NotificationSinkRegistry registry = new NotificationSinkRegistry();
        for (NotificationSink sink : sinks) {
            registry.registerSink(sink);
        }
        return new MediumResumeDispatcher(TestMessages.shipped(), registry, LOGGER);
    }

    @Test
    @DisplayName("a medium that pauses gives its own reply, for the right player")
    void routesToTheSink() {
        PausingSink pager = new PausingSink();

        Assertions.assertEquals("resumed", plain(dispatcherWith(pager).dispatch("pager", PLAYER)));
        Assertions.assertEquals(PLAYER, pager.resumedFor);
    }

    @Test
    @DisplayName("an unknown medium is named in the reply")
    void unknownMediumIsExplained() {
        String reply = plain(dispatcherWith(new PausingSink()).dispatch("telegraph", PLAYER));

        Assertions.assertTrue(reply.contains("telegraph"), reply);
        Assertions.assertTrue(reply.contains("no medium"), reply);
    }

    @Test
    @DisplayName("a medium that never pauses says it has nothing to resume")
    void unsupportedMediumIsExplained() {
        String reply = plain(dispatcherWith(new PlainSink("carrier-pigeon")).dispatch("carrier-pigeon", PLAYER));

        Assertions.assertTrue(reply.contains("Carrier Pigeon"), reply);
        Assertions.assertTrue(reply.contains("nothing to resume"), reply);
    }

    @Test
    @DisplayName("a sink that throws is contained behind a generic reply")
    void throwingSinkIsContained() {
        NotificationSink throwing = new NotificationSink() {
            @Override
            public @NotNull String mediumKey() {
                return "broken";
            }

            @Override
            public @NotNull DeliveryResult deliver(@NotNull RenderableNotification n, @NotNull UUID t) {
                return DeliveryResult.DELIVERED;
            }

            @Override
            public @NotNull Optional<Component> resume(@NotNull UUID playerUuid) {
                throw new IllegalStateException("boom");
            }
        };

        String reply = plain(dispatcherWith(throwing).dispatch("broken", PLAYER));

        Assertions.assertFalse(reply.contains("boom"), reply);
        Assertions.assertTrue(reply.contains("went wrong"), reply);
    }

    @Test
    @DisplayName("tab completion offers every registered medium")
    void suggestsRegisteredMedia() {
        Assertions.assertEquals(Set.of("pager", "carrier-pigeon"),
                Set.copyOf(dispatcherWith(new PausingSink(), new PlainSink("carrier-pigeon")).suggestions()));
    }
}
