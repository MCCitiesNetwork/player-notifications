# Medium reachability — design

## Goal

Ask each medium **once per player per delivery pass** whether it can reach that player, and use only the
media that can. An unlinked player is never handed to the Discord DM sink, and an offline player with no
usable medium costs a few checks instead of one full attempt per unread notification.

Success looks like this: a player who is offline, has no linked Discord account and has 147 unread
notifications produces one chat check, one account lookup, no renders, no `deliver` calls and no warning.

## Why

On 2026-12-21 a live server logged about 147 identical warnings in one second:

> No sink delivered notification to d8498f68-…; unsupported media: [discord-dm]. This is a standing
> misconfiguration.

The player had 147 unread `democracypost.parcel` notifications, no preference rows, and the server's
`default-media: [chat, discord-dm]`. Every delivery pass retries the player's whole unread backlog, and for
**each** notification `NotificationDelivery` and `RenderingProcessor`:

1. decode the payload and read the player's preferences from the database,
2. render the notification,
3. ask `ChatSink`, which finds the player offline,
4. ask `DiscordDmSink`, which looks up a linked account and does not deliver.

None of those answers can usefully change between two notifications in the same pass, and the backlog grows
with each new notification. No DM was sent: `DiscordDmSink` stops before contacting Discord when there is no
linked account. The waste is local, and the log line is its visible symptom.

Quieting the warning alone was tried first and dropped before release: it corrected a misleading message but
left the repeated work in place. This design removes the work.

## Design

### 1. The question: `NotificationSink#reachability` (`api.render`)

```java
/** Whether a medium can reach a player, asked before anything is rendered for them. */
public enum Reachability {
    /** Worth attempting now. Not a promise: deliver may still fail. */
    REACHABLE,
    /** Not now, but possibly later: offline, or the service is backing off. */
    UNREACHABLE,
    /** Not until something about the player changes: no linked account, or a paused one. */
    UNSUPPORTED
}

// NotificationSink
default @NotNull Reachability reachability(@NotNull UUID target) {
    return Reachability.REACHABLE;
}
```

- **It is a default method**, so sinks compiled against the current API keep working and are attempted for
  every notification, as they are today.
- **It must have no side effects**: it sends nothing, spends no rate limit and records no failure. It may
  block, and is called on the delivery thread, like `deliver`.
- **It is advice, not a guarantee.** The player may log off between the check and the send, so every sink
  keeps all the checks it makes in `deliver`.
- It is a separate enum because `DeliveryResult.DELIVERED` would be meaningless as an answer.

| Sink | `REACHABLE` | `UNREACHABLE` | `UNSUPPORTED` |
|---|---|---|---|
| `ChatSink`, `DialogSink` | player online | player offline | never |
| `DiscordDmSink` | linked and not paused | called on the main thread; bot backing off or suspended; account lookup or failure store threw | no linked account; account paused |

`DiscordDmSink` moves its existing checks, in their existing order, into one private method used by both
`reachability` and `deliver`, so the two cannot drift apart. The DM budget and the guard's permit are not
part of it, because acquiring either has an effect.

### 2. The per-pass answer: `ReachableMedia` (`api.render`)

A small, single-threaded object created for one player and one delivery pass, then discarded.

```java
public final class ReachableMedia {
    public ReachableMedia(@NotNull UUID player, @NotNull NotificationSinkRegistry sinks,
                          @NotNull NotificationPreferences preferences, @NotNull Logger logger);

    public @NotNull UUID player();

    /** Preferred, registered and reachable media for this type, in preference order. */
    public @NotNull Map<String, NotificationSink> forType(@NotNull String dataType);

    /** Drops a medium for the rest of the pass: its sink just answered UNSUPPORTED. */
    public void markUnsupported(@NotNull String medium);

    /** Logs, at most once per pass, that no medium this player prefers can ever reach them. */
    public void warnIfNoneSupported(@NotNull String dataType);
}
```

- It remembers `preferredMedia` per data type and `reachability` per medium. Different types can prefer
  different media, so both are needed. A medium is asked only if some due type prefers it.
- `SILENCED_MEDIUM` and media with no registered sink are dropped, as today.
- A `reachability` call that throws is logged and treated as `UNREACHABLE`, matching a throwing `deliver`.

### 3. Using it

**`RenderingProcessor`** gains `receiveNotification(T payload, ReachableMedia media)`. If `forType` is empty
it returns `RETAIN` without rendering. Otherwise it renders once and fans out, as now. When a sink answers
`UNSUPPORTED`, it calls `markUnsupported`. The existing `receiveNotification(T, UUID)` creates a fresh
`ReachableMedia` and delegates, so existing callers need no change.

**`NotificationDelivery`** creates one `ReachableMedia` per player in both `deliver(UUID, Instant)` and
`deliverChunk`, after the mute check, and passes it to `dispatch`. In the renderer branch, `dispatch` checks
`forType` before decoding the payload. `deliverTransient` is covered by the delegating method.

**Explicit processors are untouched.** They still take precedence and still bypass preferences, so
reachability is never consulted for them. `mail`'s RETAIN processor depends on this.

### 4. What changes for players and operators

| Player | Today | After |
|---|---|---|
| Offline, unlinked, `[chat, discord-dm]` | every notification attempted | nothing attempted; stays unread; no warning |
| Online, unlinked, `[chat, discord-dm]` | chat delivers; one warning per notification | chat delivers; no warning |
| Offline, linked, `[chat, discord-dm]` | DM sent | same |
| Unlinked, `[discord-dm]` only | one warning per notification | one warning per pass; stays unread |
| Linked, but Discord refuses the DM | attempts continue until the account is paused | one refused DM per pass, then dropped for that pass |

Two consequences to accept knowingly:

- **Pausing an account can take more passes.** With `dm-failure-limit: 2`, one large backlog can cause two
  refused DMs and a pause in a single pass today. Afterwards the second refusal comes in the next pass. This
  sends no more refused DMs in total and spreads them out, which suits the anti-quarantine goal.
- **A change during a pass is noticed at the next one.** If a player joins mid-pass, chat stays dropped for
  that pass. Join delivery starts its own pass, so they still receive everything when `deliver-on-join` is on.

The remaining "does not support this player while another medium delivered" warning now fires only when a sink
that said `REACHABLE` then answers `UNSUPPORTED`, such as a real Discord refusal. It keeps its level.

## Files

| Module | Change |
|---|---|
| `api` | add `Reachability`, `ReachableMedia`; change `NotificationSink`, `RenderingProcessor`, `ChatSink`, `DialogSink` |
| `core` | change `NotificationDelivery` |
| `platform:discord-adapter` | change `DiscordDmSink` |
| docs | `CLAUDE.md`; the fold rule in `2026-07-27-notification-renderers-design.md`; the `RenderingProcessor` limitation in `2026-11-30-discord-dm-spam-hardening-design.md` |

No schema, configuration, command or message changes. The warning rule also changes, from "at least one medium
is unsupported" to "every medium is unsupported", and lives in `warnIfNoneSupported`.

## Testing

Each test is written first and seen to fail.

- **`ReachableMedia`:** each medium is asked once across several types; preferences are read once per type;
  silenced and unregistered media are dropped; a throwing check counts as `UNREACHABLE`; a dropped medium
  stays dropped; the warning appears once, and not when any medium is merely `UNREACHABLE`.
- **`RenderingProcessor`:** nothing is rendered when no medium is reachable; a sink that does not override
  `reachability` is still attempted; `UNSUPPORTED` from `deliver` drops the medium for the next call.
- **`NotificationDelivery`** (needs Docker), for both the single and batched paths: many unread notifications
  cost one check per medium and no `deliver` calls, and all stay unread; an explicit processor still runs when
  nothing is reachable; one player's result does not affect another player in the same chunk.
- **`DiscordDmSink`:** one test per cell in the table above; `reachability` never calls the messenger, spends
  budget, takes a permit or records a failure.
- **By hand, on a live server:** `ChatSink` and `DialogSink` have no automated tests. Send several stored
  notifications to an offline, unlinked player, confirm the log is quiet, then join and confirm they arrive.

## Alternatives considered

- **Push only the new notification and leave the backlog for the next join.** Smaller, but Discord DM would
  still be tried for unlinked players, and a linked player whose DM failed temporarily would wait until they
  next join instead of being retried on the next push.
- **Remove `discord-dm` from an unlinked player's preferences.** This hard-codes one medium's rule into
  preference resolution, and the player would see a choice change that they did not make.
- **Remember the answers inside each sink for a short time.** This needs an expiry time and invalidation on
  link, unlink, join and quit. A single pass is a natural lifetime with nothing to invalidate.

## Known limitations

- **The backlog is still loaded from the database** on every pass, with one query per player, or per chunk
  when batched. Whether a row can be skipped depends on its type, since an explicit processor must run
  whatever is reachable. Revisit if loading shows up as a real cost.
- **Unread notifications still accumulate** for a player nothing can reach, until they expire or are pruned.
  This changes the cost of an unread backlog, not its size.
- **A player with only unsupported media still causes one warning per pass**, so one line per new
  notification pushed to them. That is a real problem for an operator to see.
- **`Broadcaster` and `MailNotifier` do not use this.** Each has its own loop and sends one notification per
  player, so it has no backlog to repeat over.
