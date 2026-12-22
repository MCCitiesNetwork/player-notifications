package io.github.md5sha256.playernotifications.discord;

import io.github.md5sha256.playernotifications.api.render.DeliveryResult;
import io.github.md5sha256.playernotifications.api.render.NotificationSink;
import io.github.md5sha256.playernotifications.api.render.Reachability;
import io.github.md5sha256.playernotifications.api.render.RenderableNotification;
import io.github.md5sha256.playernotifications.discord.command.MailNoticeButton;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Delivers notifications as a Discord direct message from this module's own bot.
 *
 * <p>Being a {@link NotificationSink} rather than a
 * {@link io.github.md5sha256.playernotifications.api.processor.NotificationProcessor} is deliberate:
 * a sink participates in the player's stored preferences and in the fan-out, which is what a medium
 * should do. (A bespoke processor wins dispatch precedence and therefore bypasses preferences — a
 * known quirk this module does not repeat, and one the Essentials adapter was converted off.)
 *
 * <p>Result mapping: no linked account is {@link DeliveryResult#UNSUPPORTED} — the exact case
 * {@code UNSUPPORTED}'s javadoc names — while anything transient is {@link DeliveryResult#UNREACHABLE}
 * so the notification survives to the next delivery pass.
 *
 * <p><strong>Spam protection.</strong> Discord quarantines a bot that keeps failing to DM people, and a
 * delivery pass dispatches each unseen notification separately, so one unreachable user used to cost a
 * failed DM per unread notification on every join. So:
 * <ul>
 *     <li>Each {@code UNSUPPORTED} from the messenger — Discord's permanent "cannot send to this user" or
 *     "unknown user" — is counted in the {@link DiscordDmFailureStore}. Once a user's consecutive count
 *     reaches the limit they are <em>paused</em>: answered {@code UNSUPPORTED} with no Discord request,
 *     until the player runs {@code /notifications resume discord}, which is {@link #resume}. Transient failures are not
 *     counted: they say nothing about the user, and counting them would pause everyone during an outage.
 *     A delivered DM resets the count.</li>
 *     <li>Every send spends from a {@link DiscordDmBudget}; an exhausted budget is {@code UNREACHABLE}.</li>
 *     <li>The store failing before a send means <em>no send</em> (fail closed): sending blind is exactly
 *     what this exists to stop.</li>
 *     <li>Every send goes through the bot-wide {@link DiscordBotGuard}. A {@link SendOutcome.Failed} —
 *     Discord refusing the <em>bot</em>, not one user — backs off every DM, and the next one in a row
 *     suspends them until an operator runs {@value DiscordBotControl#ENABLE_COMMAND}.</li>
 * </ul>
 */
public final class DiscordDmSink implements NotificationSink {

    private final DiscordAccountProvider accounts;
    private final DiscordMessageFactory factory;
    private final DiscordMessenger messenger;
    private final DiscordDmFailureStore failures;
    private final DiscordDmBudget budget;
    private final int failureLimit;
    private final DiscordDmPauseControl pauses;
    private final DiscordBotGuard guard;
    private final DiscordBotControl botControl;
    private final Consumer<UUID> pausedCallback;
    private final Logger logger;
    private final BooleanSupplier mainThreadCheck;

    /**
     * @param failureLimit   undeliverable DMs in a row allowed before a user is paused
     * @param pauses         answers {@link #resume}, the player's way to lift a pause this sink imposed
     * @param guard          the bot-wide circuit breaker every send goes through
     * @param botControl     persists and announces what the guard does, and answers operators
     * @param pausedCallback told the player whose Discord account this sink has just paused, once per
     *                       pause, on the delivery thread
     */
    public DiscordDmSink(
            @NotNull DiscordAccountProvider accounts,
            @NotNull DiscordMessageFactory factory,
            @NotNull DiscordMessenger messenger,
            @NotNull DiscordDmFailureStore failures,
            @NotNull DiscordDmBudget budget,
            int failureLimit,
            @NotNull DiscordDmPauseControl pauses,
            @NotNull DiscordBotGuard guard,
            @NotNull DiscordBotControl botControl,
            @NotNull Consumer<UUID> pausedCallback,
            @NotNull Logger logger) {
        this(accounts, factory, messenger, failures, budget, failureLimit, pauses, guard, botControl,
                pausedCallback, logger, DiscordDmSink::isServerMainThread);
    }

    /** Visible for testing: lets a test drive the main-thread guard without a running server. */
    DiscordDmSink(
            @NotNull DiscordAccountProvider accounts,
            @NotNull DiscordMessageFactory factory,
            @NotNull DiscordMessenger messenger,
            @NotNull DiscordDmFailureStore failures,
            @NotNull DiscordDmBudget budget,
            int failureLimit,
            @NotNull DiscordDmPauseControl pauses,
            @NotNull DiscordBotGuard guard,
            @NotNull DiscordBotControl botControl,
            @NotNull Consumer<UUID> pausedCallback,
            @NotNull Logger logger,
            @NotNull BooleanSupplier mainThreadCheck) {
        this.accounts = accounts;
        this.factory = factory;
        this.messenger = messenger;
        this.failures = failures;
        this.budget = budget;
        this.failureLimit = failureLimit;
        this.pauses = pauses;
        this.guard = guard;
        this.botControl = botControl;
        this.pausedCallback = pausedCallback;
        this.logger = logger;
        this.mainThreadCheck = mainThreadCheck;
    }

    @Override
    public @NotNull String mediumKey() {
        return DiscordMedia.DM;
    }

    @Override
    public @NotNull Component displayName() {
        // The interface default would title-case "discord-dm" into "Discord Dm".
        return Component.text("Discord DM");
    }

    /**
     * Lifts a pause on the player's Discord account: {@code /notifications resume discord}. Always
     * supported here, since this medium can pause; {@link DiscordDmPauseControl} words the reply.
     */
    @Override
    public @NotNull Optional<Component> resume(@NotNull UUID playerUuid) {
        return Optional.of(this.pauses.resume(playerUuid));
    }

    /** {@code /notifications discord status}: whether the bot-wide guard is backing off or suspended. */
    @Override
    public @NotNull Optional<Component> operatorStatus() {
        return Optional.of(this.botControl.status());
    }

    /** {@code /notifications discord enable}: lifts a bot-wide backoff or suspension. */
    @Override
    public @NotNull Optional<Component> reenable() {
        return Optional.of(this.botControl.reenable());
    }

    @Override
    public @NotNull Component description() {
        return Component.text("Direct message from the server's Discord bot");
    }

    /**
     * Unlinked and paused players are {@link Reachability#UNSUPPORTED}. Never contacts Discord, spends
     * budget or takes a permit, so a pass may ask before it has anything to send.
     */
    @Override
    public @NotNull Reachability reachability(@NotNull UUID target) {
        return switch (resolve(target)) {
            case Recipient.Found found -> Reachability.REACHABLE;
            case Recipient.NotNow notNow -> Reachability.UNREACHABLE;
            case Recipient.Unavailable unavailable -> Reachability.UNSUPPORTED;
        };
    }

    @Override
    public @NotNull DeliveryResult deliver(
            @NotNull RenderableNotification notification, @NotNull UUID target) {
        return switch (resolve(target)) {
            case Recipient.Found found -> send(notification, target, found.discordId(), found.state());
            case Recipient.NotNow notNow -> DeliveryResult.UNREACHABLE;
            case Recipient.Unavailable unavailable -> DeliveryResult.UNSUPPORTED;
        };
    }

    /** Who a DM to a player would go to, or why there is nobody to send one to. */
    private sealed interface Recipient {

        record Found(long discordId, @NotNull DmFailureState state) implements Recipient {
        }

        /** The bot is stopped, or a lookup failed: worth trying in a later pass. */
        record NotNow() implements Recipient {
        }

        /** No linked account, or a paused one. */
        record Unavailable() implements Recipient {
        }
    }

    /**
     * Every check that can be made without contacting Discord. Shared by {@link #reachability} and
     * {@link #deliver} so the two cannot disagree about who can be DMed.
     */
    private @NotNull Recipient resolve(@NotNull UUID target) {
        if (this.mainThreadCheck.getAsBoolean()) {
            this.logger.warning("Refusing to deliver a Discord DM on the main thread; "
                    + "this sink blocks on a Discord round trip");
            return new Recipient.NotNow();
        }
        // First, so a backed-off or suspended bot costs no account lookup, database read or budget.
        if (this.guard.isBlocked()) {
            this.logger.fine(() -> "Discord DMs are backing off or suspended; not sending to " + target);
            return new Recipient.NotNow();
        }

        Optional<Long> discordId;
        try {
            discordId = this.accounts.discordIdFor(target);
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING,
                    "Failed to resolve a Discord account for " + target, exception);
            return new Recipient.NotNow();
        }
        if (discordId.isEmpty()) {
            return new Recipient.Unavailable();
        }

        long id = discordId.get();

        DmFailureState state;
        try {
            state = this.failures.state(id);
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING, "Could not read the Discord DM failure record for " + target
                    + "; not sending rather than risk DMing a user Discord refuses", exception);
            return new Recipient.NotNow();
        }
        if (state.paused()) {
            this.logger.fine(() -> "Discord DMs to " + target + " are paused; not sending");
            return new Recipient.Unavailable();
        }
        return new Recipient.Found(id, state);
    }

    private @NotNull DeliveryResult send(@NotNull RenderableNotification notification, @NotNull UUID target,
                                         long id, @NotNull DmFailureState state) {
        MessageCreateData message = withMailNoticeButton(this.factory.create(notification), notification);

        // The guard's permit before the budget, so a refused permit (another delivery is already probing)
        // spends no budget; a refused budget hands the permit back, so a probe is never left dangling.
        Optional<DiscordBotGuard.Permit> permit = this.guard.tryAcquire();
        if (permit.isEmpty()) {
            return DeliveryResult.UNREACHABLE;
        }
        if (!this.budget.tryAcquire(id)) {
            this.guard.released(permit.get());
            this.logger.fine(() -> "Discord DM budget exhausted for " + target + "; deferring");
            return DeliveryResult.UNREACHABLE;
        }

        SendOutcome outcome;
        try {
            outcome = this.messenger.send(id, message);
        } catch (RuntimeException exception) {
            // Never propagate: RenderingProcessor's fan-out must reach the other media. Not counted against
            // the bot: a throw is this side's failure, not Discord refusing it.
            this.guard.released(permit.get());
            this.logger.log(Level.WARNING,
                    "Failed to send a Discord DM to " + target, exception);
            return DeliveryResult.UNREACHABLE;
        }

        return switch (outcome) {
            case SendOutcome.Delivered delivered -> {
                this.guard.succeeded(permit.get());
                if (state.consecutiveFailures() > 0) {
                    resetQuietly(id, target);
                }
                yield DeliveryResult.DELIVERED;
            }
            case SendOutcome.RecipientRefused refused -> {
                // Discord answered, so the bot itself is being accepted.
                this.guard.succeeded(permit.get());
                recordFailure(id, target);
                yield DeliveryResult.UNSUPPORTED;
            }
            case SendOutcome.Failed failed -> {
                this.botControl.handle(this.guard.failed(permit.get(), failed.reason()));
                yield DeliveryResult.UNREACHABLE;
            }
            case SendOutcome.NotSent notSent -> {
                this.guard.released(permit.get());
                yield DeliveryResult.UNREACHABLE;
            }
        };
    }

    private void resetQuietly(long discordId, @NotNull UUID target) {
        try {
            this.failures.reset(discordId);
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING,
                    "Delivered a Discord DM to " + target + " but could not clear its failure count", exception);
        }
    }

    private void recordFailure(long discordId, @NotNull UUID target) {
        DmFailureState after;
        try {
            after = this.failures.recordFailure(discordId, this.failureLimit);
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING,
                    "Could not record an undeliverable Discord DM to " + target, exception);
            return;
        }
        // Paused now almost always means paused by this call: had the user been paused already, delivery
        // would have returned before sending. Two failures to one user racing on different threads can
        // both see it and announce the pause twice; a duplicate chat line was judged not worth a lock.
        if (!after.paused()) {
            return;
        }
        this.logger.info("Discord user " + discordId + " (" + target + ") could not be DMed "
                + after.consecutiveFailures() + " times in a row; DMs to them are paused until "
                + DiscordDmPauseControl.RESUME_COMMAND);
        try {
            this.pausedCallback.accept(target);
        } catch (RuntimeException exception) {
            this.logger.log(Level.WARNING,
                    "Failed to tell " + target + " their Discord DMs were paused", exception);
        }
    }

    /**
     * Adds the "Read mail" button when this is the mail arrival notice, leaving every other message
     * exactly as the factory built it. The button is a Discord affordance for a medium-neutral notice —
     * see {@link io.github.md5sha256.playernotifications.discord.command.MailNoticeButton}.
     */
    private static @NotNull MessageCreateData withMailNoticeButton(@NotNull MessageCreateData message,
                                                                   @NotNull RenderableNotification notification) {
        return MailNoticeButton.forNotification(notification)
                .map(row -> MessageCreateBuilder.from(message).addComponents(row).build())
                .orElse(message);
    }

    /**
     * Whether we are on the server's main thread. Returns {@code false} when no server is running,
     * so the sink is usable outside Bukkit.
     */
    private static boolean isServerMainThread() {
        return Bukkit.getServer() != null && Bukkit.isPrimaryThread();
    }
}
