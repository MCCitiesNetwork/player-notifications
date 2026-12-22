# Discord DM spam hardening — design

## Goal

The adapter's bot was quarantined by Discord for suspected spam. Two goals:

1. **Stop DMing users the bot cannot reach.** After more than two failed DMs to a Discord user, the bot
   stops trying entirely until that player re-enables it with an in-game command.
2. **Close the paths by which a player can make the bot look like a spammer** — volume aimed at one
   user and bursts across many users.

## Why the bot looked like a spammer

Recorded so a future reader can tell whether this reasoning still holds.

- **Failed DMs were never remembered.** `JdaDiscordMessenger` maps `CANNOT_SEND_TO_USER` (50007) and
  `UNKNOWN_USER` (10013) to `UNSUPPORTED`, and nothing recorded it. A high ratio of failed DM attempts is
  the signal Discord's anti-spam weighs most heavily against bots.
- **A failure was multiplied by the backlog.** `NotificationDelivery` dispatches each unseen notification
  on its own and keeps going after one fails. A player who prefers `discord-dm` and has DMs closed never
  gets a notification marked seen, so with 40 unread notifications **every join cost 40 failed DMs**, and
  rejoining repeated it on demand.
- **Any player could aim DMs at anyone.** `/mail send` (default `true`) and Discord's `/mail send` had no
  cooldown, and each send produces one arrival-notice DM to the recipient. One player could make the bot
  DM a victim hundreds of times, which is what gets a bot reported.
- **Player text reached DMs as live markup.** The notice previews 100 characters of the mail.
  `DiscordMarkdownSerializer` escaped only ``\*_~|`>``, and the `plain` format escaped nothing, so
  `[free nitro](https://…)` arrived as a masked link in a message the bot sent, and bare URLs unfurled
  into previews.
- **Fan-out was unpaced.** `/broadcast --persistent`, `/notifications send` and the API's
  `enqueueAndDeliver` could open hundreds of DM channels in a few seconds.

Not a vector: `/link`, `/mail` and `/notifications` replies in Discord are ephemeral interaction responses,
not DMs, and a link requires the Discord user to redeem the code themselves, so nobody can be signed up for
DMs without acting.

## Design

Four changes. All but the cooldown and the `/notifications resume` command live in
`platform:discord-adapter`.

### 1. Failure tracking and auto-pause (adapter)

**What counts as a failure:** only Discord's two *permanent* answers, `CANNOT_SEND_TO_USER` (50007) and
`UNKNOWN_USER` (10013) — exactly what `JdaDiscordMessenger` already maps to `UNSUPPORTED`. Timeouts, a
disconnected bot, 429s, 5xx and the budget refusals below do **not** count: they say nothing about the
user, and counting them would pause every linked player during a Discord outage.

**Consecutive, reset on success:** a delivered DM resets the count to zero. When the count *reaches*
`dm-failure-limit` (default `2`, so the second consecutive failure), DMs to that Discord user are
**paused**: the sink answers `UNSUPPORTED` without contacting Discord at all. Failures before that are still
real sends; a limit above `1` exists because a 50007 can be momentary (the user briefly left the shared
guild). The first cut paused when the count *exceeded* the limit, so the default paused on the third
failure; it was tightened to "reaches" so the configured number is the failure that pauses.

**Persisted, keyed by Discord id.** Module migration `V2__discord_dm_failure.sql`:

```sql
CREATE TABLE IF NOT EXISTS DiscordDmFailure
(
    discordId           BIGINT   NOT NULL PRIMARY KEY,
    consecutiveFailures INT      NOT NULL,
    lastFailureAt       DATETIME NOT NULL,
    pausedAt            DATETIME NULL
);
```

Persisted rather than in memory so a restart does not cost each paused user another round of failures,
and so servers sharing the database share the verdict. Keyed by Discord id rather than player because
Discord is the party that refuses: relinking the same Discord account to the same or a different player
does **not** clear a pause (only `resume` does), and linking a *different* Discord account starts clean.

`DiscordDmFailureStore` (interface) / `DatabaseDiscordDmFailureStore` (MyBatis, mapper
`DiscordDmFailureMapper` + `MariaDiscordDmFailureMapper`, registered the way the link mapper is):

```java
record DmFailureState(int consecutiveFailures, boolean paused) { static final DmFailureState CLEAN = ...; }

@NotNull DmFailureState state(long discordId);              // absent row -> CLEAN
@NotNull DmFailureState recordFailure(long discordId, int limit); // upsert +1, set pausedAt when >= limit, one session
void reset(long discordId);                                  // delete the row
void resume(long discordId, int limit);                      // pausedAt = NULL, consecutiveFailures = limit - 1
```

`resume` sets the count one short of the limit, not zero, so that **one** further failure re-pauses.
Without this, a player could loop resume → a full limit of failed DMs → resume, and each loop would cost the
bot that many failures; with it, each resume costs at most one. A single delivered DM still resets to zero.

**`DiscordDmSink.deliver`**, in order:

1. Main-thread guard (unchanged).
2. Resolve the Discord id; none → `UNSUPPORTED` (unchanged).
3. `state(id)`. The store throws → `UNREACHABLE` and **no send**: fail closed, because sending blind is
   the thing this design exists to stop.
4. Paused → `UNSUPPORTED`, logged at `fine`.
5. Budget refused (section 2) → `UNREACHABLE`, logged at `fine`.
6. Send.
7. `DELIVERED` with a non-zero count → `reset(id)`. A reset that throws is logged; the result stays
   `DELIVERED`.
8. `UNSUPPORTED` → `recordFailure(id, limit)`. If this call paused the user: log at `info` and invoke the
   sink's `pausedCallback` with the player's UUID (section 3). A store failure here is logged; the result
   stays `UNSUPPORTED`.

### 2. DM budget (adapter, in memory)

`DiscordDmBudget`: sliding windows, thread-safe, injectable `Clock`.

- **Per recipient:** at most `dm-limit-per-recipient-per-minute` (default 5) and
  `dm-limit-per-recipient-per-hour` (default 30) DMs to one Discord user.
- **Global:** at most `dm-limit-global-per-minute` (default 120) DMs from the bot overall.

`boolean tryAcquire(long discordId)` checks both and consumes from both only when both allow, atomically.
A refusal returns `UNREACHABLE`. It does not block, because a blocking limiter would hold the batch thread,
and since `RenderingProcessor` fans out to every medium per player in sequence, it would also delay
**chat** for every player behind it. The semantics of a refusal therefore follow from the existing
fan-out rules: if another medium delivered, the notification is marked seen and the DM is dropped; if not,
it stays unread for the next delivery pass. Acquired before the send and not refunded on failure, because a
failed send still counts against the bot at Discord.

Windows for idle recipients are evicted, so memory scales with recently-DMed users. Non-positive limits
fall back to the defaults; there is no "unlimited" setting, on purpose.

This covers the join burst (a backlog drains at most 5 DMs a minute), a mail flood from many alts (capped
at the recipient whoever sends), and operator or API fan-out.

### 3. Re-enabling, and telling the player (adapter + API + host)

**On the medium, not the link.** A pause belongs to a *delivery medium* (the `discord-dm` sink), not to
an account link, so the way back hangs off the sink registry. An earlier cut put `resume` on
`AccountLinkProvider` as `/notifications link discord resume`. That tied the command to the `discord` link
provider, which is registered only when `embedded` is in `link-providers`, so a DiscordSRV-only server could
pause a user and offer no way back. On the sink, the command exists wherever the medium does, whatever
supplies the links.

**API (additive, binary compatible):** `NotificationSink` gains

```java
/** Re-enables delivery after this medium paused it. Empty = this medium never pauses. */
default @NotNull Optional<Component> resume(@NotNull UUID playerUuid) { return Optional.empty(); }
```

**Host:** `/notifications resume discord`, under the root `…command.preferences` permission and run off
the main thread; the host maps the `discord` literal to the `discord-dm` medium. One literal per medium
that can pause, added when such a medium exists — not a free `<medium>` argument, which would offer every
registered medium although only one has anything to resume. The logic lives in `paper.command.MediumResumeDispatcher`, which is unit tested the way
`AccountLinkDispatcher` is: a medium whose module is not installed → `notifications.resume-unknown-medium` (`<medium>`), an
empty result → `notifications.resume-unsupported` (`<name>`), and a throwing sink → `common.error`.
"Resume" is a third word beside *silence* and *mute*: a mute is player-wide and temporary, a silence is a
per-type preference, and a resume lifts a pause the medium imposed.

**Adapter:** `DiscordDmSink.resume` → `DiscordDmPauseControl.resume(UUID)`, a separate class rather than
more methods on `DiscordLinkFlow` or the sink: pausing is about delivery, not linking, and keeping the
replies in one tested place keeps the sink's own tests about delivery. It resolves the Discord id through
the **chain** (`ChainedDiscordAccountProvider`), not the embedded store, so a player linked only through
DiscordSRV can resume too. Replies (hardcoded, as all module text is):

- Not linked → "Your account is not linked to Discord."
- Not paused → "Discord DMs are already on."
- Paused → `resume(id, limit)` → "Discord DMs are back on. If the bot still can't message you — DMs
  closed, bot blocked, or you've left the server's Discord — they will pause again."

**Telling the player** (otherwise a pause is invisible). Every reminder names
`DiscordDmPauseControl.RESUME_COMMAND`, `/notifications resume discord`:

- Where the `discord` link provider exists, `link discord status` appends
  `DiscordDmPauseControl.pausedNotice` while the linked account is paused.
- When the sink pauses a user and that player is online, `pausedCallback` schedules one chat line on the
  main thread: "The bot couldn't DM your Discord account, so Discord DMs are paused. Fix it, then run
  /notifications resume discord."
- `DiscordDmPauseJoinListener` (a Bukkit listener registered by the module and unregistered in
  `shutdown`): on join, off the main thread, if the player resolves to a paused Discord id, the same line
  is sent once. The player can stop it by resuming, or by unlinking.
- Both chat reminders are registered on every server: the command they name always exists.

### 4. Mail send cooldown (host)

`paper.mail.MailCooldown`, owned by the plugin and exposed as `plugin.mailCooldown()` so that the in-game
and Discord paths share one state per sender:

```java
@NotNull Duration tryAcquire(@NotNull UUID sender); // ZERO = allowed (and recorded); else time remaining
void setCooldown(@NotNull Duration cooldown);        // applied on /notifications reload
```

- `settings.yml`: `mail-send-cooldown-seconds`, default `15`. `0` disables it; a negative value falls back
  to the default. A boxed, nullable `Long`: a key missing from an older `settings.yml` reaches a primitive
  as `0`, which here would silently mean "no cooldown", so an absent key must be distinguishable from an
  explicit `0`.
- Checked **after** `MailRecipients.resolve` succeeds, and **before** the mail is stored, so a typo does
  not cost the sender their cooldown, and a refused send stores nothing and sends no notice.
- `MailSender.SERVER_SENDER` (console) is exempt.
- `playernotifications.command.mail.send.bypass-cooldown`, default `op`, checked on the command thread
  as `MailFormatting`'s permissions are. Discord-originated sends never bypass: a Discord sender may be
  offline, and Bukkit cannot evaluate an offline player's permissions.
- Message keys `mail.send-cooldown` / `mail.send-cooldown-one` (`<seconds>`, rounded up). Discord's
  `/mail send` gets `SendResult.Rejected("You're sending mail too quickly. Try again in N seconds.")`.

Per sender rather than per recipient: the recipient side is already capped by the DM budget, and a
per-sender limit is the one that also limits chat spam.

### Settings (`discord.yml`, new keys)

```yaml
# The undeliverable DM, counted in a row (DMs closed, bot blocked, account gone), on which the bot stops
# DMing that Discord user until the player runs /notifications resume discord.
# Default 2 (the second failure pauses). 1 pauses on the first.
dm-failure-limit: 2

# Most DMs one Discord user receives per minute / per hour, and the bot sends in total per minute.
# A DM over a limit is not sent: the notification is kept if no other medium delivered it.
dm-limit-per-recipient-per-minute: 5
dm-limit-per-recipient-per-hour: 30
dm-limit-global-per-minute: 120
```

All four are plain `int`s, and an absent or non-positive value falls back to the default, like
`delivery-timeout-seconds`. Under "reaches", `dm-failure-limit: 0` would mean pausing before any failure, so
unlike `mail-send-cooldown-seconds` it needs no boxed type to tell an absent key from a meaningful `0`.

## Files touched

- **adapter:** `DiscordDmSink`, `DiscordSettings`, `DiscordAccountLinkProvider`, `DiscordModule`, `discord.yml`,
  `schema/DiscordSchemaMigrator` (V2 step); new `DiscordDmFailureStore`, `DatabaseDiscordDmFailureStore`,
  `DmFailureState`, `DiscordDmBudget`, `DiscordDmPauseControl`, `DiscordDmPauseJoinListener`, `schema/DiscordDmFailureMapper`,
  `schema/MariaDiscordDmFailureMapper`, `sql/discord/V2__discord_dm_failure.sql`.
- **api:** `NotificationSink` (`resume` default).
- **host:** new `paper/command/MediumResumeDispatcher`, `NotificationsCommand`, `MailCommand`, `PluginSettings`,
  `settings.yml`, `MessageKeys`, `messages.yml`, `paper-plugin.yml`, `PlayerNotificationsPlugin`; new
  `paper/mail/MailCooldown`. `DiscordMailService` (adapter) takes the cooldown.
- `CLAUDE.md`: the Discord adapter row, settings, the new permission, and a "Discord DM limits" note.

## Error handling

- The failure store failing before a send → `UNREACHABLE`, no send (fail closed). Failing while recording
  a result → logged; the result stands.
- The budget cannot fail; it is in memory.
- A `resume` whose store write fails → the generic "try again shortly" reply, as the link flow's
  `failure()` already does.
- The join listener and `pausedCallback` swallow and log everything: a reminder must never break a join.

## Testing

- `DiscordDmBudgetTest` (hermetic, `MutableClock`): per-minute and per-hour caps, global cap, window
  slide, a refusal of one limit consuming nothing from the other, eviction.
- `DiscordDmSinkTest`, with a fake store and messenger: paused → `UNSUPPORTED` and the messenger is never
  called; second consecutive `UNSUPPORTED` pauses and fires the callback exactly once; success resets;
  budget refusal → `UNREACHABLE` without a send; a throwing store → `UNREACHABLE` without a send.
- `DatabaseDiscordDmFailureStoreTest` (Testcontainers): upsert counting, pause exactly past the limit,
  reset, `resume` leaving the count one short of the limit; and the migrator applying V2 over an existing V1.
- `DiscordDmPauseControlTest`: the `resume` replies, resolution through the chain, `pausedNotice`;
  `DiscordAccountLinkProviderTest`: the paused line in `status`; `DiscordDmSinkTest`: `resume` delegates.
- `DiscordSettingsTest`: defaults and fallbacks for the four keys.
- Host: `MailCooldownTest` (hermetic clock: allow, refuse with remaining time, `0` disables, reload
  shortens), `MediumResumeDispatcherTest` (routing, unknown medium, empty → unsupported, a throwing sink
  contained), `PluginSettings` test
  for the key, `MessageKeysTest` (automatic). `DiscordMailService`'s test: a cooldown refusal stores
  nothing and sends no notice.
- **Live server (manual):** a real 50007 (close DMs from server members) pausing on the second
  notification; the online chat line and the join reminder; `resume` then one failure re-pausing; a mail
  flood capped at 5 DMs a minute.

## Known limitations

- **The budget is per server and resets on restart.** Several servers sharing one bot token each enforce
  their own budget, so the effective cap is that many times the configured one. Persisting a sliding
  window was judged not worth a database write per DM.
- **No digest.** A Discord-only player with a large backlog receives it at most 5 a minute, one delivery
  pass at a time, since passes run only on join and API pushes. Combining a pass into one DM would need a
  new layer in core.
- **A wide broadcast drops DMs past 120 a minute.** Online players still get chat and the notification is
  marked seen; offline Discord-only players get it at their next delivery pass.
- **DM content is not hardened**, by decision. Player-written mail previews still reach bot DMs with
  masked links (`[text](url)`), unfurling URLs and, in the `plain` format, unescaped markdown. The volume
  limits above bound how often that can happen, but not what it says.
- **The mail cooldown is per sender**, so alts get around it. The recipient-side DM cap still applies to
  them, but chat spam from alts does not.
- **A paused Discord-only player still causes a warning**, as an unlinked one does: one per delivery pass
  since `2026-12-22-medium-reachability-design.md`, where it used to be one per notification.
- **A failure from before this change is not counted:** every user starts at zero failures.
