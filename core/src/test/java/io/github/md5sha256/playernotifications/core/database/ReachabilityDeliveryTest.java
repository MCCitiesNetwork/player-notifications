package io.github.md5sha256.playernotifications.core.database;

import io.github.md5sha256.playernotifications.api.NotificationSinkRegistry;
import io.github.md5sha256.playernotifications.api.NotificationTarget;
import io.github.md5sha256.playernotifications.api.TypedNotification;
import io.github.md5sha256.playernotifications.api.processor.NotificationDisposition;
import io.github.md5sha256.playernotifications.api.render.DeliveryResult;
import io.github.md5sha256.playernotifications.api.render.NotificationSink;
import io.github.md5sha256.playernotifications.api.render.Reachability;
import io.github.md5sha256.playernotifications.api.render.RenderableNotification;
import io.github.md5sha256.playernotifications.core.NotificationDelivery;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * A delivery pass asks each medium once per player whether it can reach them, however many notifications that
 * player has unread, and attempts nothing over a medium that cannot.
 */
class ReachabilityDeliveryTest extends AbstractDatabaseTest {

    private record Ping(String message) {
    }

    /** Has its own processor. Separate from {@link Ping} because every test shares one registry. */
    private record Handled(String message) {
    }

    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();
    private static final Instant DUE =
            Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(1, ChronoUnit.MINUTES);
    private static final int BACKLOG = 5;

    private static final class CheckedSink implements NotificationSink {

        private final Map<UUID, Reachability> answers = new HashMap<>();
        private final List<UUID> checked = new ArrayList<>();
        private final List<UUID> delivered = new ArrayList<>();

        @Override
        public @NotNull String mediumKey() {
            return "checked";
        }

        @Override
        public @NotNull Reachability reachability(@NotNull UUID target) {
            this.checked.add(target);
            return this.answers.getOrDefault(target, Reachability.REACHABLE);
        }

        @Override
        public @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification,
                                               @NotNull UUID target) {
            this.delivered.add(target);
            return DeliveryResult.DELIVERED;
        }
    }

    private final Logger logger = Logger.getLogger("test.ReachabilityDeliveryTest");
    private final List<LogRecord> warnings = new ArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel() == Level.WARNING) {
                ReachabilityDeliveryTest.this.warnings.add(record);
            }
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

    private CheckedSink sink;
    private NotificationDelivery delivery;

    @BeforeEach
    void setUp() {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(this.handler);
        service.registerJsonRenderable("ping", Ping.class, (payload, target) ->
                new RenderableNotification(Component.text("Ping"), Component.text(payload.message())));
        this.sink = new CheckedSink();
        NotificationSinkRegistry sinks = new NotificationSinkRegistry();
        sinks.registerSink(this.sink);
        this.delivery = new NotificationDelivery(database, service.dataTypeRegistry(), sinks,
                player -> Set.of("checked"), this.logger);
    }

    @AfterEach
    void tearDown() {
        this.logger.removeHandler(this.handler);
    }

    private static void enqueueBacklog(UUID... targets) {
        for (int i = 0; i < BACKLOG; i++) {
            service.enqueueNotification(new TypedNotification<>("n" + i, DUE, null,
                    new NotificationTarget(List.of(targets)), "ping", new Ping("hi"), 0), false);
        }
    }

    private static int stillDue(UUID player) {
        try (SqlSessionWrapper wrapper = database.openSession()) {
            return wrapper.notificationMapper().selectDueByPlayer(player, Instant.now()).size();
        }
    }

    @Test
    @DisplayName("a single-player pass asks once for a whole backlog and leaves it unread")
    void singlePassAsksOnceForAWholeBacklog() {
        enqueueBacklog(A);
        this.sink.answers.put(A, Reachability.UNREACHABLE);

        this.delivery.deliver(A);

        Assertions.assertEquals(List.of(A), this.sink.checked);
        Assertions.assertEquals(List.of(), this.sink.delivered);
        Assertions.assertEquals(BACKLOG, stillDue(A));
        Assertions.assertEquals(0, this.warnings.size());
    }

    @Test
    @DisplayName("a batched pass asks once per player, and one player's answer does not affect another")
    void batchedPassAsksOncePerPlayer() {
        enqueueBacklog(A, B);
        this.sink.answers.put(A, Reachability.UNREACHABLE);

        this.delivery.deliver(List.of(A, B));

        Assertions.assertEquals(List.of(A, B), this.sink.checked);
        Assertions.assertEquals(BACKLOG, this.sink.delivered.size());
        Assertions.assertEquals(Set.of(B), Set.copyOf(this.sink.delivered));
        Assertions.assertEquals(BACKLOG, stillDue(A));
        Assertions.assertEquals(0, stillDue(B));
    }

    @Test
    @DisplayName("a reachable player is asked about once and sent the whole backlog")
    void reachableDeliveryAsksOnceForAWholeBacklog() {
        enqueueBacklog(A);

        this.delivery.deliver(A);

        Assertions.assertEquals(List.of(A), this.sink.checked);
        Assertions.assertEquals(BACKLOG, this.sink.delivered.size());
        Assertions.assertEquals(0, stillDue(A));
    }

    @Test
    @DisplayName("a player no medium supports causes one warning per pass, not one per notification")
    void unsupportedOnlyPlayerWarnsOncePerPass() {
        enqueueBacklog(A);
        this.sink.answers.put(A, Reachability.UNSUPPORTED);

        this.delivery.deliver(A);
        Assertions.assertEquals(1, this.warnings.size());

        this.delivery.deliver(List.of(A));
        Assertions.assertEquals(2, this.warnings.size());
        Assertions.assertEquals(BACKLOG, stillDue(A));
    }

    @Test
    @DisplayName("payloads are not decoded for a player nothing can reach")
    void undecodedWhenNothingIsReachable() {
        enqueueBacklog(A);
        try (SqlSessionWrapper wrapper = database.openSession();
             Statement statement = wrapper.session().getConnection().createStatement()) {
            statement.executeUpdate("UPDATE Notification SET notifPayload = '[1]'");
            wrapper.session().commit(true);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        this.sink.answers.put(A, Reachability.UNREACHABLE);

        this.delivery.deliver(A);

        Assertions.assertEquals(0, this.warnings.size(), "decoding would have warned about the bad payload");
    }

    @Test
    @DisplayName("an explicit processor still runs for a player nothing can reach, and no medium is asked")
    void explicitProcessorRunsWhenNothingIsReachable() {
        List<Handled> processed = new ArrayList<>();
        service.registerJsonRenderable("handled", Handled.class, (payload, target) ->
                new RenderableNotification(Component.text("Handled"), Component.text(payload.message())));
        service.dataTypeRegistry().registerProcessor(Handled.class, (payload, target) -> {
            processed.add(payload);
            return NotificationDisposition.MARK_SEEN;
        });
        service.enqueueNotification(new TypedNotification<>("handled", DUE, null,
                new NotificationTarget(List.of(A)), "handled", new Handled("hi"), 0), false);
        this.sink.answers.put(A, Reachability.UNREACHABLE);

        this.delivery.deliver(A);

        Assertions.assertEquals(List.of(new Handled("hi")), processed);
        Assertions.assertEquals(List.of(), this.sink.checked);
    }
}
