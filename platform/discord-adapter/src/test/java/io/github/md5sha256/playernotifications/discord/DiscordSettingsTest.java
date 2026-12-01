package io.github.md5sha256.playernotifications.discord;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.BufferedReader;
import java.io.StringReader;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

class DiscordSettingsTest {

    private static DiscordSettings settings(String format, String color, long timeout) {
        return new DiscordSettings("token", format, color, timeout, List.of("discordsrv"), 600L, null, 0, 0, 0, 0, 0L, 0, false);
    }

    private static DiscordSettings settingsWithLinkCodeExpiry(long seconds) {
        return new DiscordSettings("token", "embed", "#5865F2", 10L, List.of("embedded"), seconds, null, 0, 0, 0, 0, 0L, 0, false);
    }

    private static DiscordSettings settingsWithProviders(List<String> providers) {
        return new DiscordSettings("token", "embed", "#5865F2", 10L, providers, 600L, null, 0, 0, 0, 0, 0L, 0, false);
    }

    @Test
    void messageFormatParsesCaseInsensitively() {
        Assertions.assertEquals(Optional.of(DiscordMessageFormat.MARKDOWN),
                DiscordMessageFormat.parse("MarkDown"));
        Assertions.assertEquals(Optional.of(DiscordMessageFormat.PLAIN),
                DiscordMessageFormat.parse("  plain "));
    }

    @Test
    void anUnknownMessageFormatParsesToEmpty() {
        Assertions.assertEquals(Optional.empty(), DiscordMessageFormat.parse("carrier-pigeon"));
    }

    @Test
    void anUnknownMessageFormatFallsBackToEmbed() {
        Assertions.assertEquals(DiscordMessageFormat.EMBED,
                settings("carrier-pigeon", "#5865F2", 10L).resolvedMessageFormat());
    }

    @Test
    void aConfiguredMessageFormatIsUsed() {
        Assertions.assertEquals(DiscordMessageFormat.PLAIN,
                settings("plain", "#5865F2", 10L).resolvedMessageFormat());
    }

    @Test
    void embedColorParsesWithAndWithoutTheLeadingHash() {
        Assertions.assertEquals(0x5865F2, settings("embed", "#5865F2", 10L).resolvedEmbedColor());
        Assertions.assertEquals(0x5865F2, settings("embed", "5865F2", 10L).resolvedEmbedColor());
    }

    @Test
    void anUnparseableEmbedColorFallsBackToTheDiscordBlurple() {
        Assertions.assertEquals(DiscordSettings.DEFAULT_EMBED_COLOR,
                settings("embed", "not-a-colour", 10L).resolvedEmbedColor());
    }

    @Test
    void aNonPositiveDeliveryTimeoutFallsBackToTheDefault() {
        Assertions.assertEquals(DiscordSettings.DEFAULT_DELIVERY_TIMEOUT_SECONDS,
                settings("embed", "#5865F2", 0L).deliveryTimeoutSeconds());
        Assertions.assertEquals(DiscordSettings.DEFAULT_DELIVERY_TIMEOUT_SECONDS,
                settings("embed", "#5865F2", -5L).deliveryTimeoutSeconds());
    }

    @Test
    void aBlankTokenIsReportedAsUnconfigured() {
        Assertions.assertTrue(
                new DiscordSettings("   ", "embed", "#5865F2", 10L, List.of(), 600L, null, 0, 0, 0, 0, 0L, 0, false).isTokenBlank());
        Assertions.assertFalse(settings("embed", "#5865F2", 10L).isTokenBlank());
    }

    @Test
    void aConfiguredLinkCodeExpiryIsUsed() {
        Assertions.assertEquals(Duration.ofSeconds(90), settingsWithLinkCodeExpiry(90).resolvedLinkCodeExpiry());
    }

    @Test
    void aNonPositiveLinkCodeExpiryFallsBackToTheDefault() {
        Duration expected = Duration.ofSeconds(DiscordSettings.DEFAULT_LINK_CODE_EXPIRY_SECONDS);
        Assertions.assertEquals(expected, settingsWithLinkCodeExpiry(0).resolvedLinkCodeExpiry());
        Assertions.assertEquals(expected, settingsWithLinkCodeExpiry(-30).resolvedLinkCodeExpiry());
    }

    @Test
    void commandsAreEnabledWhenTheKeyIsAbsent() {
        // Boxed, so an absent key is distinguishable from an explicit false; the accessor supplies the
        // default the way resolvedMessageFormat() does.
        Assertions.assertTrue(new DiscordSettings("token", "embed", "#5865F2", 10L,
                List.of("embedded"), 600L, null, 0, 0, 0, 0, 0L, 0, false).resolvedCommandsEnabled());
    }

    @Test
    void commandsCanBeDisabledExplicitly() {
        Assertions.assertFalse(new DiscordSettings("token", "embed", "#5865F2", 10L,
                List.of("embedded"), 600L, Boolean.FALSE, 0, 0, 0, 0, 0L, 0, false).resolvedCommandsEnabled());
    }

    @Test
    void theEmbeddedProviderIsDetectedInLinkProviders() {
        // This is what decides whether /notifications link discord and the Discord /link command are registered at all.
        Assertions.assertTrue(settingsWithProviders(List.of("embedded", "discordsrv")).usesEmbeddedProvider());
        Assertions.assertTrue(settingsWithProviders(List.of("EMBEDDED")).usesEmbeddedProvider());
        Assertions.assertFalse(settingsWithProviders(List.of("discordsrv")).usesEmbeddedProvider());
        Assertions.assertFalse(settingsWithProviders(List.of()).usesEmbeddedProvider());
    }

    private static DiscordSettings settingsWithDm(int failureLimit, int perMinute, int perHour, int global) {
        return new DiscordSettings("token", "embed", "#5865F2", 10L, List.of("embedded"), 600L, null,
                failureLimit, perMinute, perHour, global, 0L, 0, false);
    }

    @Test
    void absentDmKeysFallBackToTheirDefaults() {
        DiscordSettings settings = settingsWithDm(0, 0, 0, 0);

        Assertions.assertEquals(2, settings.resolvedDmFailureLimit());
        Assertions.assertEquals(5, settings.dmLimitPerRecipientPerMinute());
        Assertions.assertEquals(30, settings.dmLimitPerRecipientPerHour());
        Assertions.assertEquals(120, settings.dmLimitGlobalPerMinute());
    }

    @Test
    void aFailureLimitOfOneIsKeptSoTheFirstFailurePauses() {
        Assertions.assertEquals(1, settingsWithDm(1, 5, 30, 120).resolvedDmFailureLimit());
    }

    @Test
    void aNegativeFailureLimitFallsBackToTheDefault() {
        Assertions.assertEquals(2, settingsWithDm(-1, 5, 30, 120).resolvedDmFailureLimit());
    }

    @Test
    void nonPositiveDmLimitsFallBackToTheirDefaults() {
        DiscordSettings settings = settingsWithDm(2, -1, -1, -1);

        Assertions.assertEquals(5, settings.dmLimitPerRecipientPerMinute());
        Assertions.assertEquals(30, settings.dmLimitPerRecipientPerHour());
        Assertions.assertEquals(120, settings.dmLimitGlobalPerMinute());
    }

    @Test
    void configuredDmValuesAreUsed() {
        DiscordSettings settings = settingsWithDm(4, 1, 2, 3);

        Assertions.assertEquals(4, settings.resolvedDmFailureLimit());
        Assertions.assertEquals(1, settings.dmLimitPerRecipientPerMinute());
        Assertions.assertEquals(2, settings.dmLimitPerRecipientPerHour());
        Assertions.assertEquals(3, settings.dmLimitGlobalPerMinute());
    }

    @Test
    void dmKeysAreReadFromYamlUnderTheirKebabCaseNames() throws Exception {
        ConfigurationNode root = YamlConfigurationLoader.builder()
                .source(() -> new BufferedReader(new StringReader("""
                        bot-token: "token"
                        message-format: embed
                        embed-color: "#5865F2"
                        link-providers:
                          - embedded
                        dm-failure-limit: 3
                        dm-limit-per-recipient-per-minute: 7
                        dm-limit-per-recipient-per-hour: 40
                        dm-limit-global-per-minute: 90
                        """)))
                .build()
                .load();
        DiscordSettings settings = root.get(DiscordSettings.class);

        Assertions.assertNotNull(settings);
        Assertions.assertEquals(3, settings.resolvedDmFailureLimit());
        Assertions.assertEquals(7, settings.dmLimitPerRecipientPerMinute());
        Assertions.assertEquals(40, settings.dmLimitPerRecipientPerHour());
        Assertions.assertEquals(90, settings.dmLimitGlobalPerMinute());
    }

    private static DiscordSettings settingsWithBotGuard(long pauseSeconds, int limit, boolean suspended) {
        return new DiscordSettings("token", "embed", "#5865F2", 10L, List.of("embedded"), 600L, null,
                0, 0, 0, 0, pauseSeconds, limit, suspended);
    }

    @Test
    void absentBotGuardKeysFallBackToTheirDefaults() {
        DiscordSettings settings = settingsWithBotGuard(0L, 0, false);

        Assertions.assertEquals(Duration.ofMinutes(5), settings.resolvedBotFailurePause());
        Assertions.assertEquals(2, settings.botFailureLimit());
        Assertions.assertFalse(settings.deliveriesSuspended());
    }

    @Test
    void nonPositiveBotGuardValuesFallBackToTheirDefaults() {
        DiscordSettings settings = settingsWithBotGuard(-5L, -1, false);

        Assertions.assertEquals(Duration.ofMinutes(5), settings.resolvedBotFailurePause());
        Assertions.assertEquals(2, settings.botFailureLimit());
    }

    @Test
    void botGuardKeysAreReadFromYamlUnderTheirKebabCaseNames() throws Exception {
        ConfigurationNode root = YamlConfigurationLoader.builder()
                .source(() -> new BufferedReader(new StringReader("""
                        bot-token: "token"
                        message-format: embed
                        embed-color: "#5865F2"
                        link-providers:
                          - embedded
                        bot-failure-pause-seconds: 60
                        bot-failure-limit: 1
                        deliveries-suspended: true
                        """)))
                .build()
                .load();
        DiscordSettings settings = root.get(DiscordSettings.class);

        Assertions.assertNotNull(settings);
        Assertions.assertEquals(Duration.ofSeconds(60), settings.resolvedBotFailurePause());
        Assertions.assertEquals(1, settings.botFailureLimit());
        Assertions.assertTrue(settings.deliveriesSuspended());
    }
}
