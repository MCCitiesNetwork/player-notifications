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
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

class MediumOperatorDispatcherTest {

    private static final Logger LOGGER = Logger.getLogger(MediumOperatorDispatcherTest.class.getName());

    static {
        // The throwing-sink tests provoke logged warnings on purpose.
        LOGGER.setLevel(Level.OFF);
    }

    /** A medium that never stops itself, so it keeps the interface's defaults. */
    private record PlainSink(String mediumKey) implements NotificationSink {

        @Override
        public @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification, @NotNull UUID target) {
            return DeliveryResult.DELIVERED;
        }
    }

    /** A medium that can stop itself, and counts re-enables. */
    private static final class StoppingSink implements NotificationSink {

        private int reenabled;

        @Override
        public @NotNull String mediumKey() {
            return "pager";
        }

        @Override
        public @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification, @NotNull UUID target) {
            return DeliveryResult.DELIVERED;
        }

        @Override
        public @NotNull Optional<Component> operatorStatus() {
            return Optional.of(Component.text("pager is suspended"));
        }

        @Override
        public @NotNull Optional<Component> reenable() {
            this.reenabled++;
            return Optional.of(Component.text("pager is back on"));
        }
    }

    /** A medium whose operator methods throw. */
    private static final class ThrowingSink implements NotificationSink {

        @Override
        public @NotNull String mediumKey() {
            return "broken";
        }

        @Override
        public @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification, @NotNull UUID target) {
            return DeliveryResult.DELIVERED;
        }

        @Override
        public @NotNull Optional<Component> operatorStatus() {
            throw new IllegalStateException("boom");
        }

        @Override
        public @NotNull Optional<Component> reenable() {
            throw new IllegalStateException("boom");
        }
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static MediumOperatorDispatcher dispatcherWith(NotificationSink... sinks) {
        NotificationSinkRegistry registry = new NotificationSinkRegistry();
        for (NotificationSink sink : sinks) {
            registry.registerSink(sink);
        }
        return new MediumOperatorDispatcher(TestMessages.shipped(), registry, LOGGER);
    }

    @Test
    @DisplayName("status is the medium's own reply")
    void statusRoutesToTheSink() {
        Assertions.assertEquals("pager is suspended", plain(dispatcherWith(new StoppingSink()).status("pager")));
    }

    @Test
    @DisplayName("enable is the medium's own reply, and reaches the medium")
    void reenableRoutesToTheSink() {
        StoppingSink pager = new StoppingSink();

        Assertions.assertEquals("pager is back on", plain(dispatcherWith(pager).reenable("pager")));
        Assertions.assertEquals(1, pager.reenabled);
    }

    @Test
    @DisplayName("a medium that is not installed is named in the reply")
    void unknownMediumIsExplained() {
        MediumOperatorDispatcher dispatcher = dispatcherWith(new StoppingSink());

        for (String reply : new String[]{plain(dispatcher.status("telegraph")), plain(dispatcher.reenable("telegraph"))}) {
            Assertions.assertTrue(reply.contains("telegraph"), reply);
            Assertions.assertTrue(reply.contains("not installed"), reply);
        }
    }

    @Test
    @DisplayName("a medium that never stops itself says so")
    void unsupportedMediumIsExplained() {
        MediumOperatorDispatcher dispatcher = dispatcherWith(new PlainSink("carrier-pigeon"));

        for (String reply : new String[]{plain(dispatcher.status("carrier-pigeon")),
                plain(dispatcher.reenable("carrier-pigeon"))}) {
            Assertions.assertTrue(reply.contains("Carrier Pigeon"), reply);
            Assertions.assertTrue(reply.contains("never stops"), reply);
        }
    }

    @Test
    @DisplayName("a sink that throws is contained behind a generic reply")
    void throwingSinkIsContained() {
        MediumOperatorDispatcher dispatcher = dispatcherWith(new ThrowingSink());

        for (String reply : new String[]{plain(dispatcher.status("broken")), plain(dispatcher.reenable("broken"))}) {
            Assertions.assertFalse(reply.contains("boom"), reply);
            Assertions.assertTrue(reply.contains("went wrong"), reply);
        }
    }
}
