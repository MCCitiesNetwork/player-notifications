# Discord bot circuit breaker — design

## Goal

When Discord itself rejects the bot (it is rate limited, its application is quarantined or flagged, Discord
errors or does not answer), stop sending Discord DMs to **everyone**:

1. The first such failure **backs off** all DMs for 5 minutes.
2. After the backoff, one DM is let through as a **probe**. If it fails too — the second failure in a row —
   DMs are **suspended** until an operator turns them back on with `/notifications discord enable`.
3. The suspension survives a restart because it **is** a config key: `deliveries-suspended` in
   `discord.yml`, which the plugin rewrites.

This follows `2026-11-30-discord-dm-spam-hardening-design.md`, which stops DMs to one *user* the bot cannot
reach. That work keys off Discord's per-user refusals; this keys off everything else.

## Why

A bot that keeps sending after Discord has started refusing it looks worse with every request: retrying
into a rate limit or a quarantine is exactly the behaviour Discord escalates against. Before this change
each such failure was `UNREACHABLE`, so the notification was retried on the next join or push, and every
retry was another request into the refusal. Nothing stopped the bot as a whole.

## Vocabulary

Kept apart from the existing words (silence, mute, resume):

- **Back off** — automatic, bot-wide, timed (`bot-failure-pause-seconds`).
- **Suspend** — automatic, bot-wide, untimed; only an operator lifts it.
- **Enable** — the operator's action that lifts a backoff or a suspension.
- A per-user **pause** (`DiscordDmFailure`) and the player's **resume** are unchanged and unrelated.

## Design

### 1. What counts as a bot failure (`JdaDiscordMessenger`)

`DiscordMessenger.send` returns a sealed `SendOutcome` instead of a `DeliveryResult`:

| Outcome | When | Sink result |
|---|---|---|
| `Delivered` | the DM was sent | `DELIVERED` |
| `RecipientRefused` | `CANNOT_SEND_TO_USER` (50007) or `UNKNOWN_USER` (10013) | `UNSUPPORTED`, counted per user as before |
| `Failed(reason)` | any other `ErrorResponseException` (429, 403/verification/quarantine codes, 5xx), any other failure of the request future, or a timeout | `UNREACHABLE`, **trips the breaker** |
| `NotSent` | bot not connected; the waiting thread was interrupted; a `RuntimeException` thrown while *building* the request | `UNREACHABLE`, does not trip |

Why timeouts and 5xx count: JDA absorbs a 429 by queueing and retrying, so from our blocking `get` a rate
limit usually looks like a timeout. Excluding timeouts would exclude the rate limit the user named.
Counting 5xx means a long Discord outage ends in a suspension an operator must lift; the user asked for
exactly that strictness, and it is cheap to undo. `NotSent` does not count because nothing reached Discord.

**Timeouts now cancel the request** (`future.cancel(false)`). Before, a timed-out DM stayed queued in JDA
and could still be sent after we had reported it unreachable — and retried it — so one notification could
arrive twice and cost two requests.

### 2. `DiscordBotGuard` (adapter, in memory, synchronized)

Phases: `ACTIVE`, `BACKING_OFF(until)`, `PROBING`, `SUSPENDED`.

```java
DiscordBotGuard(Duration backoff, int failureLimit, boolean startSuspended, Clock clock)
boolean isBlocked()                    // cheap pre-check: backing off (not yet expired), probing, suspended
Optional<Permit> tryAcquire()          // right before a send
void succeeded(Permit)
Transition failed(Permit, String reason)  // NONE, BACKED_OFF, SUSPENDED
void released(Permit)                  // the permit was taken but nothing reached Discord
boolean reenable()                     // operator: back to ACTIVE; true if it was not ACTIVE
Status status()                        // phase, consecutive failures, limit, backoff end, suspended-at, last error
```

- `ACTIVE`: every send gets a permit.
- A counted failure increments the consecutive count. Below `failureLimit` → `BACKING_OFF` until now +
  backoff; at the limit → `SUSPENDED`. So the default (2) backs off on the first failure and suspends on
  the second; `bot-failure-limit: 1` suspends on the first.
- `BACKING_OFF` past its end: the next `tryAcquire` takes the single **probe** permit (`PROBING`); everyone
  else is refused until it resolves. Probe success → `ACTIVE`, count 0. Probe failure → counted as above.
  A released probe returns to an already-expired `BACKING_OFF`, so the next send probes.
- **Generations.** Each permit carries the generation it was issued in; every trip and every `reenable`
  bumps it. Outcomes of permits from an older generation are ignored. Without this, ten DMs in flight when
  Discord starts refusing would be ten "consecutive" failures and suspend the bot instantly; with it, a
  burst costs one failure.
- In-flight successes from an older generation do not reset the count either: they say nothing about
  whether Discord is accepting the bot *now*.
- A `RecipientRefused` counts as a success for the guard: Discord answered with a per-user verdict, which
  means it is accepting the bot's requests. So a probe that hits a user with closed DMs reactivates the bot
  (and counts against that user, as before).

### 3. The sink (`DiscordDmSink.deliver`)

New order: main-thread guard → `guard.isBlocked()` → account → per-user state/paused → `guard.tryAcquire()`
→ budget (refused → `released`) → send → outcome. The early `isBlocked` check means a backed-off or
suspended bot costs no DiscordSRV lookup, no database read and no budget. A messenger that throws is
`released`, not failed.

On `Transition.BACKED_OFF` the sink logs a warning naming the reason and the backoff length. On
`SUSPENDED` it calls `DiscordBotControl.suspended()`.

### 4. `DiscordBotControl` (adapter)

Owns the operator-facing side, so the guard stays pure and testable:

- `suspended()` — writes `deliveries-suspended: true` through a `DiscordSuspensionFlag`, logs at SEVERE,
  and sends a chat line to online players holding `playernotifications.command.discord` (on the main
  thread). A failed write is logged; the in-memory suspension still holds.
- `status()` — a component: active; backing off for another *n* seconds after *reason*; probing;
  suspended since *time* after *reason* (or "set in discord.yml" when it started suspended).
- `reenable()` — `guard.reenable()`, then writes `false`. If the write fails, the reply says DMs are back on
  but `discord.yml` still says suspended, so the operator fixes it before the next restart.

`DiscordSuspensionFlag` has one implementation, `YamlLineSuspensionFlag(Path)`: it replaces only the
`deliveries-suspended:` line (any value, trailing comment, either line ending) and appends a commented key
if absent, writing through a temp file and a move. Re-serialising the whole node would strip every comment
in `discord.yml`, because Configurate's YAML loader does not keep them.

### 5. The operator command (host + API)

`NotificationSink` gains two defaults beside `resume`:

```java
default @NotNull Optional<Component> operatorStatus() { return Optional.empty(); }
default @NotNull Optional<Component> reenable() { return Optional.empty(); }
```

Empty means "this medium never stops itself". Defaults, so existing sinks compile unchanged. `DiscordDmSink`
delegates both to `DiscordBotControl`.

`MediumOperatorDispatcher` (host, like `MediumResumeDispatcher`): `status(mediumKey)` and
`reenable(mediumKey)`; unknown medium → `notifications.medium-not-installed`, empty → `notifications.
operator-unsupported`, throwing sink → `common.error`.

`/notifications discord status|enable` — a literal per medium, as with `resume`; permission
`playernotifications.command.discord` (default `op`); usable from the console; runs off the main thread.

### 6. Settings (`discord.yml`)

| Key | Default | Notes |
|---|---|---|
| `bot-failure-pause-seconds` | `300` | ≤0 → default |
| `bot-failure-limit` | `2` | the failure in a row that suspends; ≤0 → default; `1` = suspend on the first |
| `deliveries-suspended` | `false` | read at startup; **written by the plugin**. Editing it by hand takes effect on restart only (the module is not reloadable) |

`deliveries-suspended` is a plain `boolean`: an absent key reading as `false` is the right default.

## Files touched

Adapter: `SendOutcome` (new), `DiscordMessenger`, `JdaDiscordMessenger`, `DiscordBotGuard` (new),
`DiscordBotControl` (new), `DiscordSuspensionFlag` + `YamlLineSuspensionFlag` (new), `DiscordDmSink`,
`DiscordSettings`, `DiscordModule`, `discord.yml`. API: `NotificationSink`. Host:
`MediumOperatorDispatcher` (new), `NotificationsCommand`, `PlayerNotificationsPlugin`, `MessageKeys`,
`messages.yml`, `paper-plugin.yml`. Docs: `CLAUDE.md`.

## Error handling

- Flag write fails → logged; in-memory state is authoritative until restart.
- A sink throwing from `operatorStatus`/`reenable` → `common.error`, logged.
- A messenger that throws → `NotSent` semantics (released, `UNREACHABLE`).

## Testing

- `DiscordBotGuardTest` (fake clock): first failure backs off; refused while backing off; one probe after
  expiry, a second caller refused; probe success → active; probe failure → suspended; limit 1; stale
  generation ignored for failures and successes; release of a probe re-opens probing; `reenable`; starting
  suspended.
- `YamlLineSuspensionFlagTest` (temp dir): flips the line and keeps every other line and comment; CRLF kept;
  absent key appended; idempotent.
- `DiscordBotControlTest`: suspended writes `true` and announces; reenable writes `false`; a failing flag
  is reported in the reply; status wording per phase.
- `JdaDiscordMessenger` classification as a pure function of `ErrorResponse`.
- `DiscordDmSinkTest`: blocked guard sends nothing and reads nothing; a `Failed` outcome backs off the next
  delivery; a recipient refusal does not trip the guard; budget refusal releases the probe.
- `MediumOperatorDispatcherTest`; `DiscordSettingsTest` for the new defaults; `MessageKeysTest` covers keys.
- **Live server (manual):** a real failure backing off and then suspending, the file being rewritten with
  comments intact, the admin chat line, `/notifications discord status|enable` in game and from console,
  and a restart while suspended.

## Known limitations

- Per server: two servers sharing one bot token each keep their own guard and their own `discord.yml`.
- Slash-command and interaction replies are not gated. They answer a user's own action and are not the
  spam vector; gating them would also hide `/link` from a user trying to fix things.
- An operator joining after a suspension is not reminded; they learn from the console, the chat line at
  the time, or `status`.
- A Discord outage longer than the backoff ends in a suspension. Deliberate (see §1).
