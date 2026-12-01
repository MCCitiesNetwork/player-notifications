package io.github.md5sha256.playernotifications.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The real {@link DiscordMessenger}: opens a private channel and sends the message through JDA,
 * blocking up to the configured timeout.
 *
 * <p>Blocking is intentional and safe — the delivery loop already runs off the main thread, and
 * {@link DiscordDmSink} refuses to run on it. Blocking is what lets a send failure be reported as a
 * {@link SendOutcome} rather than swallowed in a callback the sink cannot observe.
 *
 * <p>See {@link #classify} for which failures count against the recipient and which against the bot.
 * A timeout counts against the bot: JDA absorbs a rate limit by queueing and retrying, so from here a
 * rate limit usually <em>looks</em> like a timeout.
 */
public final class JdaDiscordMessenger implements DiscordMessenger {

    private final DiscordBot bot;
    private final long timeoutSeconds;
    private final Logger logger;

    public JdaDiscordMessenger(@NotNull DiscordBot bot, long timeoutSeconds, @NotNull Logger logger) {
        this.bot = bot;
        this.timeoutSeconds = timeoutSeconds;
        this.logger = logger;
    }

    @Override
    public @NotNull SendOutcome send(long discordUserId, @NotNull MessageCreateData message) {
        Optional<JDA> jda = this.bot.jda();
        if (jda.isEmpty()) {
            this.logger.fine("Discord bot is not connected; deferring the DM to " + discordUserId);
            return SendOutcome.NOT_SENT;
        }

        CompletableFuture<Message> future;
        try {
            future = jda.get().openPrivateChannelById(discordUserId)
                    .flatMap(channel -> channel.sendMessage(message))
                    .submit();
        } catch (RuntimeException exception) {
            // Thrown while building the request, so nothing reached Discord: our problem, not the bot's.
            this.logger.log(Level.WARNING, "Could not build a Discord DM to " + discordUserId, exception);
            return SendOutcome.NOT_SENT;
        }

        try {
            future.get(this.timeoutSeconds, TimeUnit.SECONDS);
            return SendOutcome.DELIVERED;
        } catch (InterruptedException exception) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            return SendOutcome.NOT_SENT;
        } catch (TimeoutException exception) {
            // Cancel, or JDA keeps the request queued and may still send it after we have reported it
            // undelivered — and the notification is retried, so it would arrive twice.
            future.cancel(false);
            this.logger.warning("Timed out sending a Discord DM to " + discordUserId);
            return new SendOutcome.Failed("no answer from Discord within " + this.timeoutSeconds + "s");
        } catch (ExecutionException exception) {
            SendOutcome outcome = classify(exception.getCause());
            if (outcome instanceof SendOutcome.Failed) {
                this.logger.log(Level.WARNING, "Failed to send a Discord DM to " + discordUserId,
                        exception.getCause());
            } else {
                this.logger.fine("Discord user " + discordUserId + " cannot receive DMs from this bot");
            }
            return outcome;
        }
    }

    /**
     * Only Discord's two permanent per-user errors — the user refusing DMs from the bot, and the user not
     * existing — are {@link SendOutcome.RecipientRefused}. Everything else that came back from the request
     * is {@link SendOutcome.Failed}: rate limits, verification and quarantine errors, server errors, and
     * failures with no Discord error code at all.
     */
    static @NotNull SendOutcome classify(Throwable cause) {
        if (cause instanceof ErrorResponseException errorResponse) {
            ErrorResponse response = errorResponse.getErrorResponse();
            if (response == ErrorResponse.CANNOT_SEND_TO_USER || response == ErrorResponse.UNKNOWN_USER) {
                return SendOutcome.RECIPIENT_REFUSED;
            }
            // -1 when the response carried no JSON error body; the enum then holds the best code there is.
            int code = errorResponse.getErrorCode() == -1 ? response.getCode() : errorResponse.getErrorCode();
            return new SendOutcome.Failed("Discord error " + code + " (" + response + "): "
                    + errorResponse.getMeaning());
        }
        return new SendOutcome.Failed(cause == null
                ? "unknown failure"
                : cause.getClass().getSimpleName() + ": " + cause.getMessage());
    }
}
