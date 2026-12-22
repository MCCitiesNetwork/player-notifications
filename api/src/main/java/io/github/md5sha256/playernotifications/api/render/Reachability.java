package io.github.md5sha256.playernotifications.api.render;

/**
 * Whether a medium can reach a player, as {@link NotificationSink#reachability} answers before anything is
 * rendered for them. Separate from {@link DeliveryResult}, which reports an attempt that was made.
 */
public enum Reachability {

    /** Worth attempting now. Not a promise: the attempt may still fail. */
    REACHABLE,

    /** Not now, but possibly later: the player is offline, or the service behind the medium is backing off. */
    UNREACHABLE,

    /** Not until something about the player changes: no linked Discord account, or a paused one. */
    UNSUPPORTED
}
