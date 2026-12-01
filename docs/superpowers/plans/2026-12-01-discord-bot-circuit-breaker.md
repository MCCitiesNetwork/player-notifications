# Discord Bot Circuit Breaker Implementation Plan

**Goal:** Back off all Discord DMs for 5 minutes on a bot-level Discord failure, and suspend them (persisted
as `deliveries-suspended` in `discord.yml`) on the second in a row until `/notifications discord enable`.
**Spec:** `docs/superpowers/specs/2026-12-01-discord-bot-circuit-breaker-design.md`

Adapter tests: `./gradlew :platform:discord-adapter:test --tests "<pattern>"` (needs Docker for the
database tests only). Host tests: `./gradlew :platform:paper-plugin:test --tests "<pattern>"`.

## Task 1: `DiscordBotGuard`

**Files:** create `platform/discord-adapter/src/main/java/.../discord/DiscordBotGuard.java`; test
`DiscordBotGuardTest.java` (uses `MutableClock`).
**Interfaces:** `DiscordBotGuard(Duration, int, boolean, Clock)`, `isBlocked()`, `tryAcquire():
Optional<Permit>`, `succeeded(Permit)`, `failed(Permit, String): Transition`, `released(Permit)`,
`reenable(): boolean`, `status(): Status`; nested `Phase`, `Transition`, `Permit`, `Status`.

- [ ] Failing tests: `firstFailureBacksOff`, `refusesWhileBackingOff`, `oneProbeAfterBackoff`,
  `probeSuccessReactivates`, `probeFailureSuspends`, `limitOneSuspendsOnFirstFailure`,
  `staleFailuresAreIgnored`, `staleSuccessDoesNotReset`, `releasedProbeReopensProbing`,
  `reenableClearsEverything`, `startsSuspendedWhenTold`.
- [ ] Run — expect FAIL (stub methods return defaults).
- [ ] Implement per spec §2.
- [ ] Run — expect PASS. Commit.

## Task 2: `SendOutcome` and messenger classification

**Files:** create `SendOutcome.java`; modify `DiscordMessenger.java`, `JdaDiscordMessenger.java`
(classification as `static SendOutcome classify(Throwable)`, `cancel(false)` on timeout/interrupt);
modify `DiscordDmSink.java` to switch on the outcome (no guard yet); test `JdaDiscordMessengerTest.java`,
update `DiscordDmSinkTest.java`'s `RecordingMessenger` to return outcomes.

- [ ] Failing tests: 50007 and 10013 → `RecipientRefused`; another `ErrorResponse` → `Failed` naming it;
  a non-Discord cause → `Failed`.
- [ ] Implement; run adapter tests — PASS. Commit.

## Task 3: suspension flag, settings, control

**Files:** create `DiscordSuspensionFlag.java`, `YamlLineSuspensionFlag.java`, `DiscordBotControl.java`;
modify `DiscordSettings.java` (+ `botFailurePauseSeconds`, `botFailureLimit`, `deliveriesSuspended`),
`discord.yml`; tests `YamlLineSuspensionFlagTest`, `DiscordBotControlTest`, `DiscordSettingsTest`.

- [ ] Failing tests per spec "Testing" for these three classes.
- [ ] Implement; PASS. Commit.

## Task 4: sink wiring

**Files:** modify `DiscordDmSink.java` (guard + control), `DiscordModule.java`; test `DiscordDmSinkTest`.

- [ ] Failing tests: `aBlockedBotSendsNothingAndReadsNothing`, `aBotFailureBacksOffTheNextDelivery`,
  `aRecipientRefusalDoesNotTripTheGuard`, `aBudgetRefusalReleasesThePermit`,
  `theSecondBotFailureSuspendsAndWritesTheFlag`, `aThrowingMessengerDoesNotTripTheGuard`.
- [ ] Implement; PASS. Commit.

## Task 5: operator command

**Files:** modify `api/.../render/NotificationSink.java` (+ `operatorStatus`, `reenable`); create
`paper/command/MediumOperatorDispatcher.java`; modify `NotificationsCommand.java`,
`PlayerNotificationsPlugin.java`, `MessageKeys.java`, `messages.yml`, `paper-plugin.yml`; test
`MediumOperatorDispatcherTest`; `DiscordDmSink` overrides both.

- [ ] Failing tests: routes status/enable to the sink; unknown medium; unsupported medium; throwing sink.
- [ ] Implement; PASS; `./gradlew build`. Commit.
- [ ] The Brigadier node needs a live server — see Task 6.

## Task 6: docs and live checks

- [ ] `CLAUDE.md`: features row, command line, config keys, the rewritten-file exception, vocabulary,
  unverified row.
- [ ] Manual, on a live server:
  1. Make a DM fail with a bot-level error (e.g. revoke the bot token mid-run, or block outbound to
     discord.com) → warning logged, `status` shows backing off, no further DM attempts for 5 minutes.
  2. After 5 minutes, with the failure still present, one DM attempt → SEVERE log, op chat line,
     `discord.yml` shows `deliveries-suspended: true` with all comments intact.
  3. Restart → still suspended; `status` says it was set in `discord.yml`.
  4. `/notifications discord enable` (in game and from console) → DMs flow, file says `false`.
  5. A non-op is refused the `discord` node.
