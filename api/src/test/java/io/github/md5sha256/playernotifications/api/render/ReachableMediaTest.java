package io.github.md5sha256.playernotifications.api.render;

import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

class ReachableMediaTest {

    private static final UUID PLAYER = UUID.randomUUID();

    private static final class CheckedSink implements NotificationSink {

        private final String mediumKey;
        private final Supplier<Reachability> answer;
        private int checks;

        private CheckedSink(String mediumKey, Supplier<Reachability> answer) {
            this.mediumKey = mediumKey;
            this.answer = answer;
        }

        @Override
        public String mediumKey() {
            return this.mediumKey;
        }

        @Override
        public DeliveryResult deliver(RenderableNotification notification, UUID target) {
            throw new AssertionError("resolving reachability must not deliver");
        }

        @Override
        public Reachability reachability(UUID target) {
            Assertions.assertEquals(PLAYER, target);
            this.checks++;
            return this.answer.get();
        }
    }

    private final Logger logger = Logger.getLogger("test.ReachableMediaTest");
    private final List<LogRecord> logged = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            ReachableMediaTest.this.logged.add(record);
        }

        @Override
        public void flush() {
            // no-op
        }

        @Override
        public void close() {
            // no-op
        }
    };

    private final NotificationSinkRegistry sinks = new NotificationSinkRegistry();
    private final Map<String, Set<String>> mediaByType = new HashMap<>();
    private final List<String> typesRead = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(this.handler);
    }

    @AfterEach
    void tearDown() {
        this.logger.removeHandler(this.handler);
    }

    private CheckedSink sink(String medium, Supplier<Reachability> answer) {
        CheckedSink sink = new CheckedSink(medium, answer);
        this.sinks.registerSink(sink);
        return sink;
    }

    private CheckedSink sink(String medium, Reachability answer) {
        return sink(medium, () -> answer);
    }

    private ReachableMedia media() {
        NotificationPreferences preferences = new NotificationPreferences() {
            @Override
            public Set<String> preferredMedia(UUID player) {
                throw new AssertionError("the type-aware lookup must be used");
            }

            @Override
            public Set<String> preferredMedia(UUID player, String dataType) {
                ReachableMediaTest.this.typesRead.add(dataType);
                return ReachableMediaTest.this.mediaByType.getOrDefault(dataType, Set.of());
            }
        };
        return new ReachableMedia(PLAYER, this.sinks, preferences, this.logger);
    }

    private long warnings() {
        return this.logged.stream().filter(record -> record.getLevel() == Level.WARNING).count();
    }

    @Test
    @DisplayName("a medium preferred by several types is asked once")
    void asksEachMediumOnceAcrossTypes() {
        CheckedSink chat = sink("chat", Reachability.REACHABLE);
        this.mediaByType.put("a", Set.of("chat"));
        this.mediaByType.put("b", Set.of("chat"));
        ReachableMedia media = media();

        Assertions.assertEquals(Map.of("chat", chat), media.forType("a"));
        Assertions.assertEquals(Map.of("chat", chat), media.forType("a"));
        Assertions.assertEquals(Map.of("chat", chat), media.forType("b"));

        Assertions.assertEquals(1, chat.checks);
    }

    @Test
    @DisplayName("preferences are read once per type")
    void readsPreferencesOncePerType() {
        sink("chat", Reachability.REACHABLE);
        this.mediaByType.put("a", Set.of("chat"));
        ReachableMedia media = media();

        media.forType("a");
        media.forType("a");
        media.forType("b");

        Assertions.assertEquals(List.of("a", "b"), this.typesRead);
    }

    @Test
    @DisplayName("a medium no type prefers is never asked")
    void asksOnlyPreferredMedia() {
        sink("chat", Reachability.REACHABLE);
        CheckedSink discord = sink("discord", Reachability.REACHABLE);
        this.mediaByType.put("a", Set.of("chat"));

        media().forType("a");

        Assertions.assertEquals(0, discord.checks);
    }

    @Test
    @DisplayName("silenced, unregistered, unreachable and unsupported media are all dropped")
    void dropsSilencedUnregisteredAndUnreachable() {
        CheckedSink chat = sink("chat", Reachability.REACHABLE);
        sink("dialog", Reachability.UNREACHABLE);
        sink("discord", Reachability.UNSUPPORTED);
        // Registered under the silence marker, to prove the marker is dropped by name.
        sink(NotificationPreferences.SILENCED_MEDIUM, Reachability.REACHABLE);
        this.mediaByType.put("a", Set.of("chat", "dialog", "discord", "carrier-pigeon",
                NotificationPreferences.SILENCED_MEDIUM));

        Assertions.assertEquals(Map.of("chat", chat), media().forType("a"));
    }

    @Test
    @DisplayName("a check that throws is logged once and treated as unreachable")
    void throwingCheckIsUnreachable() {
        sink("broken", () -> {
            throw new IllegalStateException("boom");
        });
        CheckedSink chat = sink("chat", Reachability.REACHABLE);
        this.mediaByType.put("a", Set.of("broken", "chat"));
        ReachableMedia media = media();

        Assertions.assertEquals(Map.of("chat", chat), media.forType("a"));
        Assertions.assertEquals(Map.of("chat", chat), media.forType("a"));
        Assertions.assertEquals(1, warnings());
    }

    @Test
    @DisplayName("a medium marked unsupported stays dropped for every type")
    void unsupportedMediumStaysDropped() {
        CheckedSink chat = sink("chat", Reachability.REACHABLE);
        CheckedSink discord = sink("discord", Reachability.REACHABLE);
        this.mediaByType.put("a", Set.of("chat", "discord"));
        this.mediaByType.put("b", Set.of("discord"));
        ReachableMedia media = media();
        media.forType("a");

        media.markUnsupported("discord");

        Assertions.assertEquals(Map.of("chat", chat), media.forType("a"));
        Assertions.assertEquals(Map.of(), media.forType("b"));
        Assertions.assertEquals(1, discord.checks);
    }

    @Test
    @DisplayName("warns once per pass, naming the media, when none can ever reach the player")
    void warnsOncePerPassWhenNoneSupported() {
        sink("discord", Reachability.UNSUPPORTED);
        this.mediaByType.put("a", Set.of("discord"));
        this.mediaByType.put("b", Set.of("discord"));
        ReachableMedia media = media();

        media.warnIfNoneSupported("a");
        media.warnIfNoneSupported("a");
        media.warnIfNoneSupported("b");

        Assertions.assertEquals(1, warnings());
        String message = this.logged.stream().filter(record -> record.getLevel() == Level.WARNING)
                .findFirst().orElseThrow().getMessage();
        Assertions.assertTrue(message.contains("discord") && message.contains(PLAYER.toString()), message);
    }

    @Test
    @DisplayName("does not warn while any medium is only unreachable for now")
    void doesNotWarnWhenAnyIsOnlyUnreachable() {
        sink("chat", Reachability.UNREACHABLE);
        sink("discord", Reachability.UNSUPPORTED);
        this.mediaByType.put("a", Set.of("chat", "discord"));

        media().warnIfNoneSupported("a");

        Assertions.assertEquals(0, warnings());
    }

    @Test
    @DisplayName("does not warn for a silence, which is a choice rather than a fault")
    void doesNotWarnForASilence() {
        this.mediaByType.put("a", Set.of(NotificationPreferences.SILENCED_MEDIUM));

        media().warnIfNoneSupported("a");

        Assertions.assertEquals(0, warnings());
    }
}
