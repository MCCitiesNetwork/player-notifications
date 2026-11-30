# Discord DM Spam Hardening Implementation Plan

**Goal:** stop the Discord bot retrying DMs to users it cannot reach, and cap the DM volume any player can
cause, so the bot is not quarantined for spam again.
**Spec:** `docs/superpowers/specs/2026-11-30-discord-dm-spam-hardening-design.md`

Paths below abbreviate `io/github/md5sha256/playernotifications` as `…`. Adapter main is
`platform/discord-adapter/src/main/java/…/discord/`, host main `platform/paper-plugin/src/main/java/…/paper/`,
and tests mirror them under `src/test/java`. `:platform:discord-adapter:test` needs Docker.

---

## Task 1: Mail send cooldown (host)

**Files:**
- create `…/paper/mail/MailCooldown.java`, test `…/paper/mail/MailCooldownTest.java`
- modify `…/paper/PluginSettings.java`, `PluginSettingsTest.java`, `platform/paper-plugin/src/main/resources/settings.yml`
- modify `…/paper/command/MailCommand.java` (`create`, `sendNode`, `send`)
- modify `…/paper/PlayerNotificationsPlugin.java` (field, construction beside `accountLinkRegistry`,
  accessor `mailCooldown()`, `reload`, the `MailCommand.create` call)
- modify `…/paper/localisation/MessageKeys.java`, `messages.yml`, `paper-plugin.yml`

**Interfaces:**

```java
public final class MailCooldown {
    public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(15);
    public MailCooldown(@NotNull Duration cooldown, @NotNull Clock clock);
    /** ZERO = allowed and recorded; otherwise the time remaining, nothing recorded. */
    public @NotNull Duration tryAcquire(@NotNull UUID sender);
    public void setCooldown(@NotNull Duration cooldown);
    /** Whole seconds, rounded up, never below 1 for a non-zero duration. */
    public static long secondsRoundedUp(@NotNull Duration remaining);
}
// PluginSettings
@Setting("mail-send-cooldown-seconds") @Nullable Long mailSendCooldownSeconds
public @NotNull Duration resolvedMailSendCooldown(); // null/negative -> 15 s, 0 -> ZERO
// PlayerNotificationsPlugin
public @NotNull MailCooldown mailCooldown();
// MailCommand
public static final String BYPASS_COOLDOWN_PERMISSION = "playernotifications.command.mail.send.bypass-cooldown";
// MessageKeys
MAIL_SEND_COOLDOWN = "mail.send-cooldown"; MAIL_SEND_COOLDOWN_ONE = "mail.send-cooldown-one";
```

- [ ] Write the failing tests. `MailCooldownTest` (uses a local mutable `Clock` subclass, as the adapter's
  `MutableClock` is not visible here):

```java
@Test void firstSendIsAllowedAndTheSecondWaits() {
    MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), clock);
    assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
    clock.advance(Duration.ofSeconds(4));
    assertEquals(Duration.ofSeconds(11), cooldown.tryAcquire(ALEX));
}
@Test void aRefusalDoesNotRestartTheCooldown() {
    MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), clock);
    cooldown.tryAcquire(ALEX);
    clock.advance(Duration.ofSeconds(10));
    cooldown.tryAcquire(ALEX);                          // refused
    clock.advance(Duration.ofSeconds(5));
    assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
}
@Test void sendersAreIndependent() { /* ALEX acquires; STEVE still gets ZERO */ }
@Test void theConsoleIsExempt() {
    MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(15), clock);
    cooldown.tryAcquire(MailSender.SERVER_SENDER);
    assertEquals(Duration.ZERO, cooldown.tryAcquire(MailSender.SERVER_SENDER));
}
@Test void zeroDisablesIt() { /* new MailCooldown(Duration.ZERO, clock): two immediate acquires both ZERO */ }
@Test void aReloadedShorterCooldownAppliesToTheNextCheck() {
    MailCooldown cooldown = new MailCooldown(Duration.ofSeconds(60), clock);
    cooldown.tryAcquire(ALEX);
    cooldown.setCooldown(Duration.ofSeconds(5));
    clock.advance(Duration.ofSeconds(6));
    assertEquals(Duration.ZERO, cooldown.tryAcquire(ALEX));
}
@Test void remainingSecondsRoundUp() {
    assertEquals(1, MailCooldown.secondsRoundedUp(Duration.ofMillis(200)));
    assertEquals(11, MailCooldown.secondsRoundedUp(Duration.ofMillis(10_001)));
}
```

  `PluginSettingsTest`: `mail-send-cooldown-seconds: 30` → 30 s; key absent → 15 s; `0` → `ZERO`;
  `-5` → 15 s.
- [ ] Run `./gradlew :platform:paper-plugin:test --tests "*MailCooldownTest" --tests "*PluginSettingsTest"`.
  Expect FAIL: `MailCooldown` and `resolvedMailSendCooldown` do not exist.
- [ ] Implement `MailCooldown`. Store the last *accepted* send per sender in a `ConcurrentHashMap<UUID, Instant>`.
  Inside `compute`, either keep the old instant and capture the remaining time, or store `now`. Keep the
  cooldown in a `volatile Duration`. `SERVER_SENDER` and a `ZERO` cooldown return `ZERO` without recording.
  When the map holds more than 1024 entries, drop those older than the cooldown before computing.
- [ ] `PluginSettings`: add the boxed `@Nullable Long` component last, plus `resolvedMailSendCooldown()`.
  Document in the javadoc why it is boxed (an absent key must not read as `0`, which means "off").
  `settings.yml`: add the key with a comment ("Seconds a player must wait between two /mail send. 0
  turns it off. Ops bypass it with playernotifications.command.mail.send.bypass-cooldown").
- [ ] `PlayerNotificationsPlugin`: construct `this.mailCooldown = new MailCooldown(pluginSettings.resolvedMailSendCooldown(), Clock.systemUTC())`
  beside `this.accountLinkRegistry`, add the accessor next to `accountLinkRegistry()` with a javadoc line
  ("shared by in-game and Discord mail so one sender has one cooldown"), and add
  `this.mailCooldown.setCooldown(newSettings.resolvedMailSendCooldown())` in `reload`.
- [ ] `MailCommand`: `create(...)` and `sendNode(...)` take a `MailCooldown`. In `send`, compute
  `boolean bypass = sender.hasPermission(BYPASS_COOLDOWN_PERMISSION)` on the command thread, beside
  `allowedTags`. In the `Ok` branch, **before** `mailSender.send`, do:

```java
Duration wait = bypass ? Duration.ZERO : mailCooldown.tryAcquire(senderId);
if (!wait.isZero()) {
    long seconds = MailCooldown.secondsRoundedUp(wait);
    sender.sendMessage(seconds == 1
            ? messages.messageFor(MessageKeys.MAIL_SEND_COOLDOWN_ONE)
            : messages.messageFor(MessageKeys.MAIL_SEND_COOLDOWN,
                    MessageContainer.value("seconds", String.valueOf(seconds))));
    return;
}
```

  (`return` from the lambda; the switch arm is inside the `runTaskAsynchronously` lambda.)
- [ ] `MessageKeys` constants, and under `mail:` in `messages.yml`:

```yaml
  # <seconds>
  send-cooldown: '<prefix> <red>You are sending mail too quickly. Try again in</red> <white><seconds></white> <red>seconds.</red>'
  send-cooldown-one: '<prefix> <red>You are sending mail too quickly. Try again in</red> <white>1</white> <red>second.</red>'
```

- [ ] `paper-plugin.yml`: `playernotifications.command.mail.send.bypass-cooldown`, `default: op`, with
  the comment "Skips the mail-send-cooldown-seconds wait. Applies in game only: Discord sends never bypass."
- [ ] Run the same command; expect PASS. Then run `./gradlew :platform:paper-plugin:test`, which includes
  `MessageKeysTest`.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(mail): per-sender send cooldown`.

## Task 2: Cooldown on Discord `/mail send` (adapter)

**Files:** modify `…/discord/command/DiscordMailService.java`, `DiscordModule.java` (`commandListeners`),
test `…/discord/command/DiscordMailServiceTest.java`.

**Interfaces:** `DiscordMailService(MailSender, MailNotifier, MailCooldown, Function<String,UUID>, Function<UUID,String>, Logger)`.

- [ ] Write the failing test. `mailService()` gets a `MailCooldown cooldown` field built in `setUp` with
  `Duration.ofSeconds(15)` and `Clock.systemUTC()`, passed as the third argument. Add:

```java
@Test
void aSecondSendWithinTheCooldownIsRejectedAndStoresNothing() {
    DiscordMailService mail = mailService();
    mail.send(SENDER, "Steve", "one");

    DiscordMailService.SendResult second = mail.send(SENDER, "Steve", "two");

    String reason = Assertions.assertInstanceOf(DiscordMailService.SendResult.Rejected.class, second).reason();
    Assertions.assertTrue(reason.contains("too quickly"), reason);
    Assertions.assertEquals(1, this.service.enqueued().size());
    Assertions.assertEquals(List.of(RECIPIENT), this.noticed, "no second arrival notice");
}

@Test
void aRejectedRecipientDoesNotStartTheCooldown() {
    DiscordMailService mail = mailService();
    mail.send(SENDER, "Nobody", "typo");
    Assertions.assertInstanceOf(DiscordMailService.SendResult.Ok.class, mail.send(SENDER, "Steve", "hi"));
}
```

- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordMailServiceTest"`. Expect a FAIL to
  compile: the constructor has no cooldown parameter.
- [ ] Implement: once the result is known to be `Ok`, and before `this.sender.send`, call
  `Duration wait = this.cooldown.tryAcquire(sender)`. If it is non-zero, return
  `new SendResult.Rejected("You're sending mail too quickly. Try again in " + n + (n == 1 ? " second." : " seconds."))`,
  with `n = MailCooldown.secondsRoundedUp(wait)`. Add a javadoc line saying a Discord sender never
  bypasses, because Bukkit cannot evaluate an offline player's permissions. In `DiscordModule`, pass
  `plugin.mailCooldown()`.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(discord): apply the mail cooldown to Discord /mail send`.

## Task 3: `resume` on account-link providers (api + host)

**Files:** modify `api/src/main/java/…/api/link/AccountLinkProvider.java`,
`…/paper/command/AccountLinkDispatcher.java`, `…/paper/command/NotificationsCommand.java` (`linkNode`),
`MessageKeys.java`, `messages.yml`; test `…/paper/command/AccountLinkDispatcherTest.java`.

**Interfaces:**

```java
// AccountLinkProvider
default @NotNull Optional<Component> resume(@NotNull UUID playerUuid) { return Optional.empty(); }
// AccountLinkDispatcher.Action
BEGIN, STATUS, UNLINK, RESUME
// MessageKeys
LINK_RESUME_UNSUPPORTED = "link.resume-unsupported"
```

- [ ] Write the failing tests. In `RecordingProvider`, override `resume` to record `"resume"` and return
  `Optional.of(Component.text("resume reply"))`. In `routesEachAction`, add the `RESUME` assertion and
  extend the expected call list. Add:

```java
@Test
@DisplayName("a provider that does not support resume gets the unsupported message")
void resumeUnsupportedIsExplained() {
    AccountLinkProvider minimal = new AccountLinkProvider() {
        public @NotNull String providerKey() { return "telegram"; }
        public @NotNull Component begin(@NotNull UUID p) { return Component.empty(); }
        public @NotNull Component status(@NotNull UUID p) { return Component.empty(); }
        public @NotNull Component unlink(@NotNull UUID p) { return Component.empty(); }
    };
    String reply = plain(dispatcherWith(minimal).dispatch("telegram", PLAYER, AccountLinkDispatcher.Action.RESUME));
    Assertions.assertTrue(reply.contains("Telegram"), reply);
    Assertions.assertTrue(reply.contains("nothing to resume"), reply);
}
```

- [ ] Run `./gradlew :platform:paper-plugin:test --tests "*AccountLinkDispatcherTest"`. Expect a FAIL to
  compile: there is no `RESUME`.
- [ ] Implement the default method. Its javadoc: re-enables delivery the provider paused; empty means
  the provider has nothing to resume; additive, so existing implementations compile unchanged. In
  `dispatch`, map `RESUME` to `uuid -> provider.get().resume(uuid).orElseGet(() -> messages.messageFor(LINK_RESUME_UNSUPPORTED, markup("name", provider.get().displayName())))`.
  In `linkNode`, add `.then(Commands.literal("resume").executes(... Action.RESUME))` beside `status`, and
  extend the javadoc. YAML under `link:`:

```yaml
  # <name>
  resume-unsupported: '<prefix> <gold><name></gold> <yellow>has nothing to resume.</yellow>'
```

- [ ] Run `./gradlew :platform:paper-plugin:test`; expect PASS (including `MessageKeysTest`).
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(link): /notifications link <provider> resume`.

## Task 4: DM failure store and schema V2 (adapter)

**Files:**
- create `platform/discord-adapter/src/main/resources/sql/discord/V2__discord_dm_failure.sql`
- create `…/discord/DmFailureState.java`, `DiscordDmFailureStore.java`, `DatabaseDiscordDmFailureStore.java`
- create `…/discord/schema/DiscordDmFailureEntity.java`, `DiscordDmFailureMapper.java`, `MariaDiscordDmFailureMapper.java`
- modify `…/discord/schema/DiscordSchemaMigrator.java` (`DEFAULT_MIGRATIONS`)
- test: create `…/discord/DatabaseDiscordDmFailureStoreTest.java` and `…/discord/FakeDiscordDmFailureStore.java`;
  modify `…/discord/schema/DiscordSchemaMigratorTest.java`

**Interfaces:**

```java
public record DmFailureState(int consecutiveFailures, boolean paused) {
    public static final DmFailureState CLEAN = new DmFailureState(0, false);
}
public interface DiscordDmFailureStore {
    @NotNull DmFailureState state(long discordId);
    /** +1, pausing when the new count exceeds limit; one transaction; returns the state after. */
    @NotNull DmFailureState recordFailure(long discordId, int limit);
    void reset(long discordId);
    /** Unpauses, leaving the count at limit so one more failure re-pauses. False when no row. */
    boolean resume(long discordId, int limit);
}
public record DiscordDmFailureEntity(long discordId, int consecutiveFailures,
                                     @NotNull Instant lastFailureAt, @Nullable Instant pausedAt) {}
// DiscordDmFailureMapper: selectByDiscordId, upsertFailure(discordId, now), pauseIfOver(discordId, limit, now),
//                         deleteByDiscordId(discordId), resume(discordId, limit)
```

- [ ] Write the failing tests. `DatabaseDiscordDmFailureStoreTest` follows
  `DatabaseDiscordAccountLinkStoreTest` (`DiscordSchemaTestSupport.migratedDatabase()`, closed in `@AfterEach`):

```java
@Test void anUnknownIdIsClean() { assertEquals(DmFailureState.CLEAN, store.state(ID)); }
@Test void failuresCountAndPauseOnlyPastTheLimit() {
    assertEquals(new DmFailureState(1, false), store.recordFailure(ID, 2));
    assertEquals(new DmFailureState(2, false), store.recordFailure(ID, 2));
    assertEquals(new DmFailureState(3, true), store.recordFailure(ID, 2));
    assertEquals(new DmFailureState(3, true), store.state(ID));
}
@Test void aLimitOfZeroPausesOnTheFirstFailure() {
    assertTrue(store.recordFailure(ID, 0).paused());
}
@Test void resetClearsTheRow() {
    store.recordFailure(ID, 2); store.reset(ID);
    assertEquals(DmFailureState.CLEAN, store.state(ID));
}
@Test void resumeUnpausesAtTheLimitSoOneMoreFailureRepauses() {
    for (int i = 0; i < 3; i++) store.recordFailure(ID, 2);
    assertTrue(store.resume(ID, 2));
    assertEquals(new DmFailureState(2, false), store.state(ID));
    assertTrue(store.recordFailure(ID, 2).paused());
}
@Test void resumeWithoutARowReportsFalse() { assertFalse(store.resume(ID, 2)); }
@Test void idsAreIndependent() { /* pause ID; OTHER stays CLEAN */ }
```

  In `DiscordSchemaMigratorTest`, replace every `List.of(1)` with `chainVersions()`, defined as
  `DiscordSchemaMigrator.defaultMigrations().stream().map(DiscordMigrationStep::version).toList()`. In
  `migratesAFreshDatabase`, assert `tableExists(schema, "DiscordDmFailure")`. Add:

```java
@Test
@DisplayName("a database at V1 is upgraded to V2 without touching its links")
void upgradesFromV1() throws Exception {
    String schema = freshSchema();
    try (Database database = databaseFor(schema)) {
        DiscordSchemaMigrator.migrate(database, DiscordSchemaMigrator.defaultMigrations().subList(0, 1), LOGGER);
        execute(schema, "INSERT INTO DiscordAccountLink VALUES (UNHEX(REPEAT('ab', 16)), 42, NOW())");
        DiscordSchemaMigrator.migrate(database, LOGGER);
        Assertions.assertEquals(List.of(1, 2), appliedVersions(schema));
        Assertions.assertTrue(tableExists(schema, "DiscordDmFailure"));
    }
}
```

  (`migrate(Database, List, Logger)` is package-private and the test is in the same package.)
  `FakeDiscordDmFailureStore` is an in-memory `Map<Long, DmFailureState>` with the same semantics, plus
  `boolean failNext` to throw `IllegalStateException`. It is used by Tasks 7 and 8.
- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DmFailureStore*" --tests "*DiscordSchemaMigratorTest"`.
  Expect FAIL: the types and the table are missing.
- [ ] Implement. Copy the V2 script's DDL from the spec, with a header comment in V1's style: why the key
  is the Discord id, why `pausedAt` is nullable, and the single-statement constraint. Write the comment
  without a `;` anyway. Add `new DiscordMigrationStep(2, "discord dm failure", "sql/discord/V2__discord_dm_failure.sql")`.
  Maria SQL:

```sql
-- upsertFailure
INSERT INTO DiscordDmFailure (discordId, consecutiveFailures, lastFailureAt, pausedAt)
VALUES (#{discordId}, 1, #{now}, NULL)
ON DUPLICATE KEY UPDATE consecutiveFailures = consecutiveFailures + 1, lastFailureAt = #{now}
-- pauseIfOver
UPDATE DiscordDmFailure SET pausedAt = #{now}
WHERE discordId = #{discordId} AND pausedAt IS NULL AND consecutiveFailures > #{limit}
-- resume
UPDATE DiscordDmFailure SET pausedAt = NULL, consecutiveFailures = #{limit} WHERE discordId = #{discordId}
-- deleteByDiscordId / selectByDiscordId: as the link mapper's, with @ConstructorArgs for the entity
```

  `DatabaseDiscordDmFailureStore` uses one session per call, with `recordFailure` doing upsert, pause and
  select in **one** session and one commit. It registers the mapper with `hasMapper`/`addMapper`, exactly
  as `DatabaseDiscordAccountLinkStore#mapper` does, and truncates instants to seconds. `state` maps a
  missing row to `CLEAN` and otherwise to `new DmFailureState(count, pausedAt != null)`.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(discord): persist consecutive DM failures (schema V2)`.

## Task 5: DM budget (adapter)

**Files:** create `…/discord/DiscordDmBudget.java`, test `…/discord/DiscordDmBudgetTest.java`.

**Interfaces:**

```java
public final class DiscordDmBudget {
    public DiscordDmBudget(int perRecipientPerMinute, int perRecipientPerHour, int globalPerMinute, @NotNull Clock clock);
    public synchronized boolean tryAcquire(long discordId);
    synchronized int trackedRecipients(); // visible for testing
}
```

- [ ] Write the failing tests (`MutableClock.atEpoch()`):

```java
@Test void perRecipientMinuteCap() {
    DiscordDmBudget budget = new DiscordDmBudget(2, 10, 100, clock);
    assertTrue(budget.tryAcquire(A)); assertTrue(budget.tryAcquire(A)); assertFalse(budget.tryAcquire(A));
    assertTrue(budget.tryAcquire(B), "another recipient is unaffected");
    clock.advance(Duration.ofSeconds(61));
    assertTrue(budget.tryAcquire(A));
}
@Test void perRecipientHourCap() {
    DiscordDmBudget budget = new DiscordDmBudget(100, 3, 100, clock);
    for (int i = 0; i < 3; i++) { assertTrue(budget.tryAcquire(A)); clock.advance(Duration.ofMinutes(5)); }
    assertFalse(budget.tryAcquire(A));
    clock.advance(Duration.ofMinutes(50));          // first send now > 1 h old
    assertTrue(budget.tryAcquire(A));
}
@Test void globalCapAcrossRecipients() {
    DiscordDmBudget budget = new DiscordDmBudget(10, 10, 3, clock);
    assertTrue(budget.tryAcquire(1)); assertTrue(budget.tryAcquire(2)); assertTrue(budget.tryAcquire(3));
    assertFalse(budget.tryAcquire(4));
}
@Test void aRefusalConsumesNothing() {
    DiscordDmBudget budget = new DiscordDmBudget(1, 10, 2, clock);
    budget.tryAcquire(A);
    assertFalse(budget.tryAcquire(A));              // recipient-refused: must not spend global
    assertTrue(budget.tryAcquire(B));
}
@Test void idleRecipientsAreEvicted() {
    DiscordDmBudget budget = new DiscordDmBudget(5, 30, 120, clock);
    budget.tryAcquire(A);
    clock.advance(Duration.ofMinutes(61));
    budget.tryAcquire(B);
    assertEquals(1, budget.trackedRecipients());
}
```

- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordDmBudgetTest"`. Expect a FAIL to
  compile.
- [ ] Implement: a global `ArrayDeque<Instant>` pruned to the last minute, and a
  `HashMap<Long, ArrayDeque<Instant>>` per recipient pruned to the last hour, where the minute count is
  the number of entries newer than `now - 1 min`. Check all three caps first, then append `now` to both
  deques. A full sweep that prunes and removes empty deques runs whenever `now` has passed `nextSweep`
  (once a minute). Write class javadoc for: non-blocking and why (chat shares the fan-out thread),
  in-memory and per server, and not refunded on failure.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(discord): per-recipient and global DM budget`.

## Task 6: Settings keys (adapter)

**Files:** modify `…/discord/DiscordSettings.java`, `platform/discord-adapter/src/main/resources/discord.yml`,
test `…/discord/DiscordSettingsTest.java`.

**Interfaces:** new components, appended after `commandsEnabled`:
`@Setting("dm-failure-limit") @Nullable Integer dmFailureLimit`,
`@Setting("dm-limit-per-recipient-per-minute") int dmLimitPerRecipientPerMinute`,
`@Setting("dm-limit-per-recipient-per-hour") int dmLimitPerRecipientPerHour`,
`@Setting("dm-limit-global-per-minute") int dmLimitGlobalPerMinute`.
Methods: `int resolvedDmFailureLimit()`, plus constants `DEFAULT_DM_FAILURE_LIMIT = 2`, `DEFAULT_DM_PER_RECIPIENT_PER_MINUTE = 5`,
`DEFAULT_DM_PER_RECIPIENT_PER_HOUR = 30`, `DEFAULT_DM_GLOBAL_PER_MINUTE = 120`.

- [ ] Write the failing tests. Append `, null, 0, 0, 0` to the three existing helper constructors. Add a
  helper `settingsWithDm(Integer failureLimit, int perMinute, int perHour, int global)` and the tests:
  absent → defaults (`2`, `5`, `30`, `120`); `0` failure limit stays `0`; negative failure limit → `2`;
  non-positive limits → defaults; explicit values kept. Add one YAML round trip through
  `ModuleConfigs`-style loading. If `DiscordSettingsTest` has no YAML helper, use the `YamlConfigurationLoader`
  pattern from the host's `PluginSettingsTest`, so the kebab-case keys are verified.
- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordSettingsTest"`. Expect a FAIL to
  compile.
- [ ] Implement the defaults in the compact constructor for the three `int`s, and
  `resolvedDmFailureLimit()` for the nullable one. Extend the record javadoc with why the failure limit
  is boxed. Add the four keys to `discord.yml` with the comments from the spec's Settings section.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(discord): DM failure and budget settings`.

## Task 7: Wire tracking and budget into the sink (adapter)

**Files:** modify `…/discord/DiscordDmSink.java`, `DiscordModule.java` (sink construction only, with
`uuid -> {}` as the callback for now), test `…/discord/DiscordDmSinkTest.java`.

**Interfaces:**

```java
public DiscordDmSink(@NotNull DiscordAccountProvider accounts, @NotNull DiscordMessageFactory factory,
                     @NotNull DiscordMessenger messenger, @NotNull DiscordDmFailureStore failures,
                     @NotNull DiscordDmBudget budget, int failureLimit,
                     @NotNull Consumer<UUID> pausedCallback, @NotNull Logger logger);
// package-private overload adding BooleanSupplier mainThreadCheck, as today
```

- [ ] Write the failing tests. Rebuild the `sink(...)` helper and the main-thread test's constructor call
  over a `FakeDiscordDmFailureStore`, `new DiscordDmBudget(1000, 1000, 1000, Clock.systemUTC())`, limit
  `2`, and a callback that records into `List<UUID> paused`. Add:

```java
@Test void aPausedUserIsUnsupportedWithoutContactingDiscord() {
    failures.put(4242L, new DmFailureState(3, true));
    RecordingMessenger messenger = RecordingMessenger.returning(DeliveryResult.DELIVERED);
    assertEquals(DeliveryResult.UNSUPPORTED, sink(linked(4242L), messenger).deliver(NOTIFICATION, PLAYER));
    assertEquals(0, messenger.calls);
}
@Test void theThirdConsecutiveFailurePausesAndNotifiesOnce() {
    DiscordDmSink sink = sink(linked(4242L), RecordingMessenger.returning(DeliveryResult.UNSUPPORTED));
    for (int i = 0; i < 3; i++) sink.deliver(NOTIFICATION, PLAYER);
    assertTrue(failures.state(4242L).paused());
    assertEquals(List.of(PLAYER), paused);
    sink.deliver(NOTIFICATION, PLAYER);              // short-circuits; no second callback
    assertEquals(List.of(PLAYER), paused);
}
@Test void transientFailuresAreNotCounted() {
    DiscordDmSink sink = sink(linked(4242L), RecordingMessenger.returning(DeliveryResult.UNREACHABLE));
    for (int i = 0; i < 5; i++) sink.deliver(NOTIFICATION, PLAYER);
    assertEquals(DmFailureState.CLEAN, failures.state(4242L));
}
@Test void aDeliveryResetsTheCount() {
    failures.put(4242L, new DmFailureState(2, false));
    sink(linked(4242L), RecordingMessenger.returning(DeliveryResult.DELIVERED)).deliver(NOTIFICATION, PLAYER);
    assertEquals(DmFailureState.CLEAN, failures.state(4242L));
}
@Test void anExhaustedBudgetIsUnreachableWithoutSending() {
    DiscordDmBudget tight = new DiscordDmBudget(1, 1, 1, Clock.systemUTC());
    RecordingMessenger messenger = RecordingMessenger.returning(DeliveryResult.DELIVERED);
    DiscordDmSink sink = sink(linked(4242L), messenger, tight);
    sink.deliver(NOTIFICATION, PLAYER);
    assertEquals(DeliveryResult.UNREACHABLE, sink.deliver(NOTIFICATION, PLAYER));
    assertEquals(1, messenger.calls);
}
@Test void aPausedUserDoesNotSpendBudget() { /* paused id + tight budget: other id still delivers */ }
@Test void aFailingStoreSendsNothing() {
    failures.failNext = true;
    RecordingMessenger messenger = RecordingMessenger.returning(DeliveryResult.DELIVERED);
    assertEquals(DeliveryResult.UNREACHABLE, sink(linked(4242L), messenger).deliver(NOTIFICATION, PLAYER));
    assertEquals(0, messenger.calls);
}
```

  (`linked(id)` is `new FixedProvider(Optional.of(id))`. Add a `sink(accounts, messenger, budget)` overload.)
- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordDmSinkTest"`. Expect a FAIL to
  compile.
- [ ] Implement steps 3–8 of the spec's `DiscordDmSink.deliver` exactly, in that order. Add a class
  javadoc paragraph saying which errors count and why it fails closed. Log at `info` on pause:
  "Discord user <id> (<player>) could not be DMed <n> times in a row; DMs to them are paused until
  /notifications resume discord-dm". In `DiscordModule`, build
  `new DiscordDmBudget(settings.dmLimitPerRecipientPerMinute(), settings.dmLimitPerRecipientPerHour(), settings.dmLimitGlobalPerMinute(), Clock.systemUTC())`
  and `new DatabaseDiscordDmFailureStore(plugin.database(), Clock.systemUTC())` after the migration, and
  pass `settings.resolvedDmFailureLimit()`.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `fix(discord): pause DMs after repeated undeliverable sends, cap DM volume`.

## Task 8: Resume command, status line, reminders (adapter)

**Files:** create `…/discord/DiscordDmPauseControl.java`, `…/discord/DiscordDmPauseJoinListener.java`,
test `…/discord/DiscordDmPauseControlTest.java`; modify `DiscordAccountLinkProvider.java`,
`DiscordAccountLinkProviderTest.java`, `DiscordModule.java`.

**Interfaces:**

```java
public final class DiscordDmPauseControl {
    public static final String RESUME_COMMAND = DiscordLinkFlow.LINK_COMMAND + " resume";
    public DiscordDmPauseControl(@NotNull DiscordAccountProvider accounts, @NotNull DiscordDmFailureStore failures,
                                 int failureLimit, @NotNull Logger logger);
    public @NotNull Component resume(@NotNull UUID playerUuid);
    /** The paused line when the player's linked account is paused; empty otherwise or on a store failure (logged). */
    public @NotNull Optional<Component> pausedNotice(@NotNull UUID playerUuid);
    public static @NotNull Component pausedMessage();
}
public DiscordAccountLinkProvider(@NotNull DiscordLinkFlow flow, @NotNull DiscordDmPauseControl pauses);
public final class DiscordDmPauseJoinListener implements Listener {
    public DiscordDmPauseJoinListener(@NotNull DiscordDmPauseControl pauses, @NotNull Executor asyncExecutor);
    @EventHandler(priority = EventPriority.MONITOR) public void onJoin(@NotNull PlayerJoinEvent event);
}
```

- [ ] Write the failing tests. `DiscordDmPauseControlTest` uses `FakeDiscordDmFailureStore`, an accounts
  provider resolving `PLAYER → 4242L`, and limit `2`:

```java
@Test void resumeWhenNotLinked() { assertTrue(plain(control(unlinked).resume(PLAYER)).contains("not linked")); }
@Test void resumeWhenNotPaused() { assertTrue(plain(control.resume(PLAYER)).contains("already on")); }
@Test void resumeUnpausesAtTheLimit() {
    failures.put(4242L, new DmFailureState(3, true));
    assertTrue(plain(control.resume(PLAYER)).contains("back on"));
    assertEquals(new DmFailureState(2, false), failures.state(4242L));
}
@Test void resumeOnAStoreFailureSaysTryAgain() { failures.failNext = true; /* reply contains "try again" */ }
@Test void pausedNoticeOnlyWhenPaused() {
    assertEquals(Optional.empty(), control.pausedNotice(PLAYER));
    failures.put(4242L, new DmFailureState(3, true));
    assertTrue(plain(control.pausedNotice(PLAYER).orElseThrow()).contains(DiscordDmPauseControl.RESUME_COMMAND));
}
@Test void pausedNoticeSwallowsStoreFailures() { failures.failNext = true; assertEquals(Optional.empty(), control.pausedNotice(PLAYER)); }
```

  In `DiscordAccountLinkProviderTest`, construct the provider with a pause control. Add: `status` for a
  linked, paused player contains both the link line and `RESUME_COMMAND`; `resume` returns a present
  reply.
- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordDmPauseControlTest" --tests "*DiscordAccountLinkProviderTest"`.
  Expect a FAIL to compile.
- [ ] Implement. Use the reply wording from the spec's section 3, coloured as `DiscordLinkFlow`'s are:
  green for success, yellow for state, red for failure. `pausedMessage()` is the spec's chat line, with the
  command in aqua. In the provider, `status` is `flow.status(p)`, followed by `Component.newline()` and the
  notice when present. `resume` is `Optional.of(pauses.resume(p))`. The join listener does
  `asyncExecutor.execute(() -> pauses.pausedNotice(uuid).ifPresent(player::sendMessage))`, wrapped in a
  try/catch that logs at `fine`. In `DiscordModule`:
  - build the store and the pause control **before** the sink;
  - when `settings.usesEmbeddedProvider()`, make the sink callback
    `uuid -> Bukkit.getScheduler().runTask(plugin, () -> { Player p = Bukkit.getPlayer(uuid); if (p != null) p.sendMessage(DiscordDmPauseControl.pausedMessage()); })`,
    register the join listener with `plugin.getServer().getPluginManager().registerEvents(listener, plugin)`,
    and keep it in a field;
  - otherwise make the callback `uuid -> {}` (the sink already logs);
  - pass the pause control to `new DiscordAccountLinkProvider(linkFlow, pauses)`;
  - in `shutdown`, call `HandlerList.unregisterAll(this.joinListener)` when the field is set, before the
    bot goes down, and null it.

  The listener and the module wiring need a live server, so they fall under `implement`'s live-server
  exception. They are verified in Task 9.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(discord): /notifications resume discord-dm and pause reminders`.

## Task 9: Live verification and docs

Live-server checks. Run with `./gradlew :platform:paper-plugin:runServer`, MariaDB running, the
discord-adapter installed and a test bot whose Discord account shares a guild with yours. If any step fails,
use `debug` before changing code.

1. Link with `/notifications link discord` → `/link <code>`, and set `discord-dm` for `test` in
   `/notifications preferences`.
2. In Discord, turn off "Allow direct messages from server members" for that guild, or block the bot.
3. Run `/notifications test` three times. Expect three failed sends in the log, the `info` pause line, and
   the chat line telling you to resume. Check `SELECT * FROM DiscordDmFailure`: count 3, `pausedAt` set.
4. Run `/notifications test` again. Expect no Discord request: the log has no send failure.
5. Rejoin. Expect the reminder line. `/notifications link discord status` shows the paused line.
6. Re-allow DMs, then run `/notifications resume discord-dm` and expect "back on". Run
   `/notifications test` and expect a DM, after which the row is deleted.
7. Repeat step 2, run `/notifications resume discord-dm` again, then one `/notifications test`. Expect an immediate
   re-pause.
8. From a second account, send mail to the first one six times within a minute, with
   `mail-send-cooldown-seconds: 0` and that account's mail preference set to `discord-dm`. Expect at most
   five DMs. Then set the cooldown back to 15, run `/notifications reload`, and send twice quickly. Expect
   the cooldown message.
9. Run `/notifications resume telegraph` and expect the unknown-medium message. Run
   `/notifications resume chat` and expect "Chat has nothing to resume".
10. With `link-providers: [discordsrv]` only, and a player linked through DiscordSRV: repeat steps 2–6.
    Expect the pause, the reminders and `/notifications resume discord-dm` to work, while
    `/notifications link discord` reports linking unavailable.

- [ ] Run checks 1–10 and record the results in `CLAUDE.md`'s "Unverified on a live server" table: a new row
  for this feature, partly run where applicable.
- [ ] `CLAUDE.md` changes:
  - **Features table:** add a row "Discord DM limits | 3rd consecutive 50007/10013 pauses a Discord id
    (`DiscordDmFailure`, module V2) until `/notifications resume discord-dm`, which leaves one failure of
    slack; per-recipient/global in-memory DM budget, over budget = `UNREACHABLE`; per-sender mail cooldown
    shared with Discord | `2026-11-30-discord-dm-spam-hardening-design.md`".
  - **Configuration:** add `mail-send-cooldown-seconds` (nullable; `0` = off).
  - **Player commands:** add `link [provider] [status|resume]`.
  - **Persistence:** note the module's V2.
  - **Mail row:** mention the cooldown and the `…mail.send.bypass-cooldown` perm.
- [ ] Run `./gradlew build` (fresh, full).
- [ ] Commit `docs: record Discord DM spam hardening`.

---

# Follow-up: resume on the medium, not the link

Tasks 3 and 8 put `resume` on `AccountLinkProvider` (`/notifications link discord resume`). Because the
`discord` link provider exists only when `embedded` is in `link-providers`, a DiscordSRV-only server could
pause a user with no way back. The spec's section 3 now hangs `resume` off `NotificationSink`. These tasks
move it there. `AccountLinkProvider#resume` never shipped (it only exists in `1.6.0-SNAPSHOT`), so removing
it breaks no released API.

## Task 10: `NotificationSink#resume` and `/notifications resume <medium>` (api + host)

**Files:** modify `api/…/api/render/NotificationSink.java`, `…/paper/command/NotificationsCommand.java`,
`PlayerNotificationsPlugin.java` (construct the dispatcher, pass it to `NotificationsCommand.create`),
`MessageKeys.java`, `messages.yml`; create `…/paper/command/MediumResumeDispatcher.java` and its test.

**Interfaces:**

```java
// NotificationSink
default @NotNull Optional<Component> resume(@NotNull UUID playerUuid) { return Optional.empty(); }
// MediumResumeDispatcher
public MediumResumeDispatcher(@NotNull MessageContainer messages, @NotNull NotificationSinkRegistry sinks, @NotNull Logger logger);
public @NotNull Component dispatch(@NotNull String mediumKey, @NotNull UUID playerUuid);
public @NotNull Collection<String> suggestions();
// MessageKeys
NOTIFICATIONS_RESUME_UNKNOWN_MEDIUM = "notifications.resume-unknown-medium"; // <medium>
NOTIFICATIONS_RESUME_UNSUPPORTED = "notifications.resume-unsupported";       // <name>
```

- [ ] Write the failing test `MediumResumeDispatcherTest` (`TestMessages.shipped()`, a real
  `NotificationSinkRegistry`). It covers: a sink returning `Optional.of(text("resumed"))` → that reply,
  with the player passed through; a medium nobody registered → a reply naming it with "no medium"; a sink
  not overriding `resume` (e.g. `ChatSink`-like) → a reply naming its display name and "nothing to
  resume"; a throwing sink → "went wrong", no exception; `suggestions()` = `registeredMedia()`.
- [ ] Run `./gradlew :platform:paper-plugin:test --tests "*MediumResumeDispatcherTest"`. Expect it not to
  compile, then FAIL against a stub that returns `Component.empty()`.
- [ ] Implement. Add the default method with javadoc: a pause is the medium's own decision, empty means
  it never pauses, and it is additive. Look the sink up with `getSink`, then `resume(uuid).orElseGet(unsupported)`
  inside a try/catch that logs at warning and returns `common.error`. In `NotificationsCommand`, add
  `.then(resumeNode(messages, resumeDispatcher, asyncExecutor))`: the literal `resume`, then a word argument
  `medium` with suggestions from the dispatcher, executed through the same `run` + `reply` helpers that
  the link nodes use. Add the YAML under `notifications:`:

```yaml
  # /notifications resume <medium>. <medium>
  resume-unknown-medium: '<prefix> <red>There is no medium called</red> <white><medium></white><red>.</red>'
  # <name>
  resume-unsupported: '<prefix> <gold><name></gold> <yellow>has nothing to resume.</yellow>'
```

- [ ] Run `./gradlew :platform:paper-plugin:test`; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat: /notifications resume <medium>`.

## Task 11: Discord sink resumes; reminders everywhere (adapter)

**Files:** modify `DiscordDmSink.java` (constructor takes a `DiscordDmPauseControl`, plus `resume`),
`DiscordDmPauseControl.java` (`RESUME_COMMAND = "/notifications resume " + DiscordMedia.DM`),
`DiscordAccountLinkProvider.java` (drop the `resume` override), `DiscordModule.java` (register the callback
and join listener unconditionally); tests `DiscordDmSinkTest`, `DiscordAccountLinkProviderTest`.

- [ ] Write the failing tests. In `DiscordDmSinkTest`, check that `resume` on a paused, linked player
  unpauses and returns a present reply. In `DiscordAccountLinkProviderTest`, replace `resumeDelegates` with
  "the link provider does not offer resume": `provider.resume(PLAYER)` is empty. Also assert that
  `RESUME_COMMAND` is `/notifications resume discord-dm`.
- [ ] Run `./gradlew :platform:discord-adapter:test --tests "*DiscordDmSinkTest" --tests "*DiscordAccountLinkProviderTest" --tests "*DiscordDmPauseControlTest"`.
  Expect FAIL.
- [ ] Implement. The sink's `resume` returns `Optional.of(pauses.resume(uuid))`. In `DiscordModule`, build
  the pause control before the sink and pass it in; drop the `linkProviderRegistered` condition around the
  `onPaused` callback and the join listener, and update the comment.
- [ ] Run the same command; expect PASS.
- [ ] Run `./gradlew build`.
- [ ] Commit `feat(discord): resume paused DMs through the medium on every server`.

## Task 12: Remove `resume` from account linking (api + host)

**Files:** modify `AccountLinkProvider.java`, `AccountLinkDispatcher.java` (drop `Action.RESUME`),
`NotificationsCommand.java` (drop the `link <provider> resume` node and its javadoc mention),
`MessageKeys.java` and `messages.yml` (drop `link.resume-unsupported`), `AccountLinkDispatcherTest`.

- [ ] Remove the `resume` assertions and the `resumeUnsupportedIsExplained` test from
  `AccountLinkDispatcherTest`, then remove the production code. This is a deletion; the regression guard is
  the suite still compiling and passing, plus `MessageKeysTest` checking keys both ways.
- [ ] Run `./gradlew build`; expect PASS.
- [ ] Commit `refactor(link): drop resume from account linking`.

## Task 13: Docs

- [ ] In `CLAUDE.md`, update the Discord DM limits row, the player-commands list (`/notifications resume
  <medium>`, `link [provider] [status]`), `NotificationSink` in the API list, and Known gaps (drop the
  DiscordSRV-only `DELETE`). Re-word Task 9's live checks to use `/notifications resume discord-dm`, and add
  a check on a DiscordSRV-only server.
- [ ] Run `./gradlew build`.
- [ ] Commit `docs: resume on the medium`.
