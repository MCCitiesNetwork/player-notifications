package io.github.md5sha256.playernotifications.discord;

import io.github.md5sha256.playernotifications.api.link.AccountLinkProvider;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.UUID;

/**
 * Surfaces this module's account linking to the host as {@code /notifications link discord}.
 *
 * <p>A thin delegate over {@link DiscordLinkFlow} — and, for {@code resume} and the paused line in
 * {@code status}, over {@link DiscordDmPauseControl} — for the same reason the module's former root command
 * was: every decision and every message lives in those, which are unit tested, and this class has nothing
 * left to get wrong.
 *
 * <p>Registered only when {@code link-providers} lists {@code embedded} — a DiscordSRV-only server has
 * nothing for a code to be redeemed into, so it offers no linking rather than a command that cannot work.
 */
public final class DiscordAccountLinkProvider implements AccountLinkProvider {

    private final DiscordLinkFlow flow;
    private final DiscordDmPauseControl pauses;

    public DiscordAccountLinkProvider(@NotNull DiscordLinkFlow flow, @NotNull DiscordDmPauseControl pauses) {
        this.flow = flow;
        this.pauses = pauses;
    }

    @Override
    public @NotNull String providerKey() {
        return DiscordMedia.LINK_PROVIDER_KEY;
    }

    @Override
    public @NotNull Component begin(@NotNull UUID playerUuid) {
        return this.flow.begin(playerUuid);
    }

    @Override
    public @NotNull Component status(@NotNull UUID playerUuid) {
        Component status = this.flow.status(playerUuid);
        return this.pauses.pausedNotice(playerUuid)
                .map(notice -> status.append(Component.newline()).append(notice))
                .orElse(status);
    }

    @Override
    public @NotNull Component unlink(@NotNull UUID playerUuid) {
        return this.flow.unlink(playerUuid);
    }

    @Override
    public @NotNull Optional<Component> resume(@NotNull UUID playerUuid) {
        return Optional.of(this.pauses.resume(playerUuid));
    }
}
