package io.github.md5sha256.playernotifications.discord;

import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Set;

/** How a failed request is classified: against the recipient, or against the bot. */
class JdaDiscordMessengerTest {

    private static ErrorResponseException discordError(ErrorResponse response) {
        return ErrorResponseException.create(response, new Response(new IOException("test"), Set.of()));
    }

    @Test
    @DisplayName("closed DMs and an unknown user are refusals of the recipient")
    void recipientRefusals() {
        Assertions.assertEquals(SendOutcome.RECIPIENT_REFUSED,
                JdaDiscordMessenger.classify(discordError(ErrorResponse.CANNOT_SEND_TO_USER)));
        Assertions.assertEquals(SendOutcome.RECIPIENT_REFUSED,
                JdaDiscordMessenger.classify(discordError(ErrorResponse.UNKNOWN_USER)));
    }

    @Test
    @DisplayName("any other Discord error counts against the bot and is named in the reason")
    void otherDiscordErrorsAreBotFailures() {
        SendOutcome outcome = JdaDiscordMessenger.classify(discordError(ErrorResponse.USER_MUST_BE_VERIFIED));

        SendOutcome.Failed failed = Assertions.assertInstanceOf(SendOutcome.Failed.class, outcome);
        Assertions.assertTrue(failed.reason().contains(String.valueOf(ErrorResponse.USER_MUST_BE_VERIFIED.getCode())),
                failed.reason());
    }

    @Test
    @DisplayName("a failure that is not a Discord error response still counts against the bot")
    void nonDiscordFailuresAreBotFailures() {
        SendOutcome outcome = JdaDiscordMessenger.classify(new IOException("connection reset"));

        SendOutcome.Failed failed = Assertions.assertInstanceOf(SendOutcome.Failed.class, outcome);
        Assertions.assertTrue(failed.reason().contains("connection reset"), failed.reason());
    }
}
