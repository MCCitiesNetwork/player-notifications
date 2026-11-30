package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;
import org.spongepowered.configurate.objectmapping.meta.Required;
import org.spongepowered.configurate.objectmapping.meta.Setting;

import java.time.Duration;
import java.util.List;

/**
 * Discord adapter settings, deserialized from {@code discord.yml} via Configurate.
 *
 * <p>The timeout is a {@code long} of seconds rather than a {@link java.time.Duration} because
 * Configurate 4.2.0 ships no {@code Duration} serializer (see "Configuration" in {@code CLAUDE.md}).
 * Malformed values resolve to a documented default rather than failing module startup: an operator
 * mistyping a colour should not cost them the whole medium.
 *
 * @param botToken                this module's own bot token — it cannot share DiscordSRV's, whose
 *                                JDA is relocated and so not type-compatible with ours
 * @param messageFormat           {@code embed}, {@code markdown} or {@code plain}
 * @param embedColor              the embed accent colour used when a notification's title carries no
 *                                colour of its own, as {@code #RRGGBB}
 * @param deliveryTimeoutSeconds  how long a single DM send may block before it counts as unreachable
 * @param linkProviders           ordered {@link DiscordAccountProvider} keys forming the lookup chain
 * @param linkCodeExpirySeconds   how long a {@code /notifications link discord} code stays redeemable
 * @param commandsEnabled         whether the bot registers {@code /mail} and {@code /notifications};
 *                                boxed, and so deliberately not {@code @Required}, because an absent
 *                                key must be distinguishable from an explicit {@code false} — see
 *                                {@link #commandsEnabled()}
 * @param dmFailureLimit          undeliverable DMs in a row allowed before DMs to that Discord user are
 *                                paused; boxed for the same reason as {@code commandsEnabled}, since
 *                                {@code 0} is meaningful (pause on the first failure) and an absent key must
 *                                not read as it — see {@link #resolvedDmFailureLimit()}
 * @param dmLimitPerRecipientPerMinute most DMs one Discord user is sent per minute
 * @param dmLimitPerRecipientPerHour   most DMs one Discord user is sent per hour
 * @param dmLimitGlobalPerMinute       most DMs the bot sends per minute in total
 */
@ConfigSerializable
public record DiscordSettings(
        @Setting("bot-token")
        @Required
        String botToken,

        @Setting("message-format")
        @Required
        String messageFormat,

        @Setting("embed-color")
        @Required
        String embedColor,

        @Setting("delivery-timeout-seconds")
        long deliveryTimeoutSeconds,

        @Setting("link-providers")
        @Required
        List<String> linkProviders,

        @Setting("link-code-expiry-seconds")
        long linkCodeExpirySeconds,

        @Setting("commands-enabled")
        @Nullable Boolean commandsEnabled,

        @Setting("dm-failure-limit")
        @Nullable Integer dmFailureLimit,

        @Setting("dm-limit-per-recipient-per-minute")
        int dmLimitPerRecipientPerMinute,

        @Setting("dm-limit-per-recipient-per-hour")
        int dmLimitPerRecipientPerHour,

        @Setting("dm-limit-global-per-minute")
        int dmLimitGlobalPerMinute
) {

    /** Discord's own "blurple", used when {@code embed-color} cannot be parsed. */
    public static final int DEFAULT_EMBED_COLOR = 0x5865F2;

    /** Used when {@code delivery-timeout-seconds} is absent or non-positive. */
    public static final long DEFAULT_DELIVERY_TIMEOUT_SECONDS = 15L;

    /** Used when {@code link-code-expiry-seconds} is absent or non-positive. Ten minutes. */
    public static final long DEFAULT_LINK_CODE_EXPIRY_SECONDS = 600L;

    /** Used when {@code dm-failure-limit} is absent or negative: the third failure in a row pauses. */
    public static final int DEFAULT_DM_FAILURE_LIMIT = 2;

    /** Used when {@code dm-limit-per-recipient-per-minute} is absent or non-positive. */
    public static final int DEFAULT_DM_PER_RECIPIENT_PER_MINUTE = 5;

    /** Used when {@code dm-limit-per-recipient-per-hour} is absent or non-positive. */
    public static final int DEFAULT_DM_PER_RECIPIENT_PER_HOUR = 30;

    /** Used when {@code dm-limit-global-per-minute} is absent or non-positive. */
    public static final int DEFAULT_DM_GLOBAL_PER_MINUTE = 120;

    public DiscordSettings {
        if (deliveryTimeoutSeconds <= 0) {
            deliveryTimeoutSeconds = DEFAULT_DELIVERY_TIMEOUT_SECONDS;
        }
        if (linkCodeExpirySeconds <= 0) {
            linkCodeExpirySeconds = DEFAULT_LINK_CODE_EXPIRY_SECONDS;
        }
        // No "unlimited": a non-positive limit is a mistake or an absent key, never a request to let the
        // bot DM without bound — which is what got it quarantined.
        if (dmLimitPerRecipientPerMinute <= 0) {
            dmLimitPerRecipientPerMinute = DEFAULT_DM_PER_RECIPIENT_PER_MINUTE;
        }
        if (dmLimitPerRecipientPerHour <= 0) {
            dmLimitPerRecipientPerHour = DEFAULT_DM_PER_RECIPIENT_PER_HOUR;
        }
        if (dmLimitGlobalPerMinute <= 0) {
            dmLimitGlobalPerMinute = DEFAULT_DM_GLOBAL_PER_MINUTE;
        }
    }

    /**
     * Whether the bot registers {@code /mail} and {@code /notifications}, defaulting to {@code true}.
     *
     * <p>{@code false} leaves {@code /link} registered, so a server that wants Discord as a delivery
     * medium only can have that without also exposing mail sending from Discord.
     */
    /**
     * How many undeliverable DMs in a row a Discord user may cost the bot before DMs to them are paused;
     * the pause happens when the count <em>exceeds</em> this. {@code 0} is honoured, so the first failure
     * pauses, and an absent or negative value means {@link #DEFAULT_DM_FAILURE_LIMIT}.
     */
    public int resolvedDmFailureLimit() {
        return this.dmFailureLimit == null || this.dmFailureLimit < 0
                ? DEFAULT_DM_FAILURE_LIMIT
                : this.dmFailureLimit;
    }

    public boolean resolvedCommandsEnabled() {
        return this.commandsEnabled == null || this.commandsEnabled;
    }

    /** How long an issued {@code /notifications link discord} code stays redeemable. */
    public @NotNull Duration resolvedLinkCodeExpiry() {
        return Duration.ofSeconds(this.linkCodeExpirySeconds);
    }

    /**
     * Whether {@code link-providers} lists the plugin's own link table.
     *
     * <p>This is what decides whether {@code /notifications link discord} and the Discord {@code /link} slash command are
     * registered at all: an operator who deliberately runs DiscordSRV-only gets no dead command, and no
     * separate config key is needed to say so.
     */
    public boolean usesEmbeddedProvider() {
        return this.linkProviders.stream()
                .anyMatch(key -> key != null
                        && key.trim().equalsIgnoreCase(EmbeddedDiscordAccountProvider.PROVIDER_KEY));
    }

    /** Whether the token is missing — the module refuses to start rather than register a dead sink. */
    public boolean isTokenBlank() {
        return this.botToken.isBlank();
    }

    /** The configured format, falling back to {@link DiscordMessageFormat#EMBED} on an unknown name. */
    public @NotNull DiscordMessageFormat resolvedMessageFormat() {
        return DiscordMessageFormat.parse(this.messageFormat).orElse(DiscordMessageFormat.EMBED);
    }

    /**
     * The configured embed colour as a packed RGB int, accepting {@code #RRGGBB} or {@code RRGGBB}
     * and falling back to {@link #DEFAULT_EMBED_COLOR} on anything else.
     */
    public int resolvedEmbedColor() {
        String value = this.embedColor.trim();
        if (value.startsWith("#")) {
            value = value.substring(1);
        }
        try {
            return Integer.parseInt(value, 16) & 0xFFFFFF;
        } catch (NumberFormatException exception) {
            return DEFAULT_EMBED_COLOR;
        }
    }
}
