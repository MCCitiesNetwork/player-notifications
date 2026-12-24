# Medium Reachability Implementation Plan

**Goal:** Ask each medium once per player per delivery pass whether it can reach that player, and use only
the media that can.
**Spec:** `docs/superpowers/specs/2026-12-22-medium-reachability-design.md`

Baseline test counts on `bee75ee`: api 46, core 166, paper-plugin 355, discord-adapter 306,
essentials-mail-converter 21.

## Task 1: `Reachability`, `ReachableMedia` and `RenderingProcessor` (`api`)

**Files:** create `api/.../api/render/Reachability.java`, `ReachableMedia.java`; modify
`NotificationSink.java`, `RenderingProcessor.java`, `sink/ChatSink.java`, `sink/DialogSink.java`; test
`ReachableMediaTest.java` (new), `RenderingProcessorTest.java`.
**Interfaces:** `NotificationSink#reachability(UUID): Reachability` (default `REACHABLE`);
`ReachableMedia(UUID, NotificationSinkRegistry, NotificationPreferences, Logger)` with `player()`,
`forType(String): Map<String, NotificationSink>`, `markUnsupported(String)`, `warnIfNoneSupported(String)`;
`RenderingProcessor#receiveNotification(T, ReachableMedia)`.

- [ ] Add the types and signatures as stubs that filter nothing.
- [ ] Failing tests, `ReachableMediaTest`: `asksEachMediumOnceAcrossTypes`, `readsPreferencesOncePerType`,
  `asksOnlyPreferredMedia`, `dropsSilencedUnregisteredAndUnreachable`, `throwingCheckIsUnreachable`,
  `unsupportedMediumStaysDropped`, `warnsOncePerPassWhenNoneSupported`,
  `doesNotWarnWhenAnyIsOnlyUnreachable`, `doesNotWarnForASilence`.
- [ ] Failing tests, `RenderingProcessorTest`: `rendersNothingWhenNothingIsReachable`,
  `unsupportedDeliveryDropsTheMediumForTheNextPayload`, `noWarningForAnOfflineUnlinkedPlayer`; change
  `warnsWhenAllUnsupported` so every medium answers `UNSUPPORTED`.
- [ ] Run `./gradlew :api:test` — expect FAIL on those behaviours.
- [ ] Implement per spec §1–3. `ChatSink` and `DialogSink` answer from `Bukkit.getPlayer`; they need a live
  server, so they are checked by hand in Task 4.
- [ ] Run `./gradlew :api:test` — expect PASS. Commit.

## Task 2: one `ReachableMedia` per player per pass (`core`)

**Files:** modify `core/.../core/NotificationDelivery.java` (`deliver(UUID, Instant)`, `deliverChunk`,
`dispatch`); test `core/.../database/ReachabilityDeliveryTest.java` (new, needs Docker).

- [ ] Failing tests: `singlePassAsksOnceForAWholeBacklog`, `batchedPassAsksOncePerPlayer`,
  `reachableDeliveryAsksOnceForAWholeBacklog`, `unsupportedOnlyPlayerWarnsOncePerPass`,
  `undecodedWhenNothingIsReachable`. Characterisation (passes before and after):
  `explicitProcessorRunsWhenNothingIsReachable`.
- [ ] Run `./gradlew :core:test --tests "*ReachabilityDeliveryTest"` — expect FAIL: one check per
  notification.
- [ ] Create a `ReachableMedia` after the mute check, pass it to `dispatch`, and check `forType` before
  decoding in the renderer branch.
- [ ] Run `./gradlew :core:test` — expect PASS. Commit.

## Task 3: `DiscordDmSink#reachability` (`platform:discord-adapter`)

**Files:** modify `DiscordDmSink.java`; test `DiscordDmSinkTest.java`.

- [ ] Failing tests: `reachabilityOf…` for an unlinked, paused, suspended-bot, main-thread, throwing-lookup
  and failing-store player; `reachabilityOfALinkedPlayerHasNoSideEffects`.
- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordDmSinkTest"` — expect FAIL (the default
  answers `REACHABLE`).
- [ ] Extract the main-thread, guard, lookup and pause checks from `deliver`, in order, into one private
  method that both callers use.
- [ ] Run the same command — expect PASS. Commit.

## Task 4: documentation and the live check

**Files:** `CLAUDE.md`; `2026-07-27-notification-renderers-design.md` (fold rule, known limitation);
`2026-11-30-discord-dm-spam-hardening-design.md` (the `RenderingProcessor` limitation).

- [ ] Update the documents. Run `./gradlew build`. Commit.
- [ ] By hand on a live server with `default-media: [chat, discord-dm]` (**not yet run**):
  1. `/notifications send` three stored notifications to an offline, unlinked player: no warning is logged.
  2. That player joins: all three arrive in chat, with no "does not support this player" warning.
  3. The same for a player who prefers only `dialog`.
  4. A linked, offline player still receives a Discord DM.
