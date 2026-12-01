package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;

/**
 * What became of one {@link DiscordMessenger#send} — finer than a
 * {@link io.github.md5sha256.playernotifications.api.render.DeliveryResult}, because the sink treats a
 * refusal aimed at one user ({@link RecipientRefused}) and a refusal aimed at the bot ({@link Failed})
 * very differently: the first pauses that user, the second trips the {@link DiscordBotGuard}.
 */
public sealed interface SendOutcome {

    SendOutcome DELIVERED = new Delivered();
    SendOutcome RECIPIENT_REFUSED = new RecipientRefused();
    SendOutcome NOT_SENT = new NotSent();

    /** Discord accepted the DM. */
    record Delivered() implements SendOutcome {
    }

    /**
     * Discord refused this <em>recipient</em> permanently: {@code CANNOT_SEND_TO_USER} (DMs closed, bot
     * blocked, no shared guild) or {@code UNKNOWN_USER}. Says nothing about the bot as a whole.
     */
    record RecipientRefused() implements SendOutcome {
    }

    /**
     * Discord refused, failed or did not answer the bot: rate limited, quarantined or otherwise flagged,
     * a server error, a timeout. Counts against the bot, not the recipient.
     *
     * @param reason a short description for logs and {@code /notifications discord status}
     */
    record Failed(@NotNull String reason) implements SendOutcome {
    }

    /** Nothing reached Discord: the bot is not connected, or the attempt was abandoned before sending. */
    record NotSent() implements SendOutcome {
    }
}
