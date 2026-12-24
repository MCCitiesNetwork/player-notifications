package io.github.md5sha256.playernotifications.api.render;

import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.UUID;

/**
 * Delivers a {@link RenderableNotification} over a single medium (chat, a dialog, Essentials mail, a
 * Discord DM, ...). One sink is written per medium, independent of the payload types that flow through it
 * — this is the other half of the N + M split described by {@link NotificationRenderer}.
 */
public interface NotificationSink {

    /**
     * The medium key this sink is registered under in the {@link io.github.md5sha256.playernotifications.api.NotificationSinkRegistry}
     * (e.g. {@code "chat"}, {@code "dialog"}, {@code "essentials-mail"}, {@code "discord-dm"}).
     */
    @NotNull String mediumKey();

    /**
     * Attempts to deliver the given notification to the given target over this sink's medium.
     */
    @NotNull DeliveryResult deliver(@NotNull RenderableNotification notification, @NotNull UUID target);

    /**
     * Whether this medium can reach the player at all, asked once per player per delivery pass so that a
     * backlog of unread notifications does not cost one doomed attempt each.
     *
     * <p>Must have no side effects: it sends nothing, spends no rate limit and records no failure. It is
     * advice rather than a guarantee, since the player may log off before the send, so {@link #deliver}
     * must keep its own checks. May block, and is called on the delivery thread, like {@link #deliver}.
     *
     * <p>Defaults to {@link Reachability#REACHABLE}, so a sink written before this existed is attempted for
     * every notification, as it always was.
     */
    default @NotNull Reachability reachability(@NotNull UUID target) {
        return Reachability.REACHABLE;
    }

    /**
     * A human-readable name for this medium, used to label it in player-facing UI such as the
     * notification preferences dialog. Naming stays with the medium owner, consistent with the N + M
     * ownership model: whoever writes the sink names it.
     *
     * <p>Defaults to a title-cased rendering of {@link #mediumKey()} ({@code "essentials-mail"} becomes
     * {@code "Essentials Mail"}), so existing and third-party sinks need no change.
     */
    default @NotNull Component displayName() {
        return Component.text(titleCase(mediumKey()));
    }

    /**
     * An optional one-line explanation of what this medium does, shown alongside {@link #displayName()}
     * as a tooltip. Defaults to empty, meaning "no tooltip".
     */
    default @NotNull Component description() {
        return Component.empty();
    }

    /**
     * Title-cases a medium key: {@code '-'} and {@code '_'} separate words, each word is capitalized,
     * and words are rejoined with spaces.
     */
    private static @NotNull String titleCase(@NotNull String mediumKey) {
        StringBuilder builder = new StringBuilder(mediumKey.length());
        boolean startOfWord = true;
        for (int i = 0; i < mediumKey.length(); i++) {
            char c = mediumKey.charAt(i);
            if (c == '-' || c == '_') {
                builder.append(' ');
                startOfWord = true;
                continue;
            }
            builder.append(startOfWord ? Character.toUpperCase(c) : Character.toLowerCase(c));
            startOfWord = false;
        }
        String titled = builder.toString();
        return titled.isEmpty() ? mediumKey : titled;
    }

    /**
     * Re-enables delivery to the player after this medium paused it: the reply to
     * {@code /notifications resume …}. A medium may pause a player itself when the service behind it
     * keeps refusing them. The Discord DM sink, for one, stops DMing a user its bot repeatedly cannot reach,
     * because a bot that keeps trying is flagged as a spammer.
     *
     * <p>Distinct from the player's mute, which is theirs and covers every medium, and from a silence, which
     * is a standing per-type preference. A pause is the medium's decision, and this is the player's way to
     * lift it.
     *
     * <p>Defaults to empty, meaning this medium never pauses and so has nothing to resume; the host then
     * replies with a generic message. It is a default rather than an abstract method so that sinks written
     * before it existed compile and run unchanged. May block, and is called off the main thread.
     */
    default @NotNull Optional<Component> resume(@NotNull UUID playerUuid) {
        return Optional.empty();
    }

    /**
     * Describes, for an operator, whether this medium has stopped delivering to <em>everyone</em> of its own
     * accord: the reply to {@code /notifications <medium> status}. The Discord DM sink, for one, backs off and
     * then suspends every DM when Discord refuses its bot.
     *
     * <p>Distinct from {@link #resume}, which lifts a stop on one player. Defaults to empty, meaning this
     * medium never stops itself; the host then replies with a generic message. May block, and is called off
     * the main thread.
     */
    default @NotNull Optional<Component> operatorStatus() {
        return Optional.empty();
    }

    /**
     * Lifts a stop this medium put on delivery to everyone — the reply to {@code /notifications <medium>
     * enable}. Empty under the same contract as {@link #operatorStatus()}. May block, and is called off the
     * main thread.
     */
    default @NotNull Optional<Component> reenable() {
        return Optional.empty();
    }
}
