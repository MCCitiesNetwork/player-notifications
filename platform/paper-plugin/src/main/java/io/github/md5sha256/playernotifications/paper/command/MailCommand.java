package io.github.md5sha256.playernotifications.paper.command;

import com.minecraftcitiesnetwork.pluginInfrastructure.configurate.MessageContainer;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import io.github.md5sha256.playernotifications.paper.inbox.InboxRouter;
import io.github.md5sha256.playernotifications.paper.localisation.MessageKeys;
import io.github.md5sha256.playernotifications.paper.mail.MailCooldown;
import io.github.md5sha256.playernotifications.paper.mail.MailFormatting;
import io.github.md5sha256.playernotifications.paper.mail.MailNotifier;
import io.github.md5sha256.playernotifications.paper.mail.MailRecipients;
import io.github.md5sha256.playernotifications.paper.mail.MailSender;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The player-facing {@code /mail} command: a second, {@code mail}-filtered view over the same inbox
 * machinery {@code /notifications} uses, plus {@code send}.
 *
 * <p>The bare root opens the mail-filtered inbox dialog; {@code list}/{@code read}/{@code dismiss}/
 * {@code clear} are its chat fallback, mirroring {@code NotificationsCommand}'s shape exactly. Those
 * branches are player-only — they act on <i>your</i> inbox, and the console has none. {@code send} is
 * not: it acts on someone else's inbox, so it runs for any {@code CommandSender} and attributes a
 * non-player one to {@code MailSender.SERVER_SENDER}.
 *
 * <p>Every branch dispatches off the main thread — all of it does blocking JDBC, and {@code send}
 * additionally resolves an offline recipient through {@code Bukkit.getOfflinePlayer}, which can touch
 * disk.
 */
public final class MailCommand {

    public static final String PERMISSION = "playernotifications.command.mail";

    /**
     * Gates {@code send} on top of the root {@link #PERMISSION}, the same additive-gate shape
     * {@code NotificationsCommand.LINK_PERMISSION} uses: a server can make mail read-only for a rank
     * without hiding the inbox. Brigadier {@code requires} nest, so revoking the root hides {@code send}
     * too.
     */
    public static final String SEND_PERMISSION = "playernotifications.command.mail.send";

    /**
     * Skips {@code mail-send-cooldown-seconds}. Default {@code op}. In game only: a Discord-originated
     * send never bypasses, because its sender may be offline and Bukkit cannot evaluate an offline
     * player's permissions.
     */
    public static final String BYPASS_COOLDOWN_PERMISSION = "playernotifications.command.mail.send.bypass-cooldown";

    public static final String DESCRIPTION = "Read and send mail";

    private static final String PAGE_ARGUMENT = "page";
    private static final String INDEX_ARGUMENT = "entry";
    private static final String PLAYER_ARGUMENT = "player";
    private static final String MESSAGE_ARGUMENT = "message";

    private MailCommand() {
    }

    @NotNull
    public static LiteralCommandNode<CommandSourceStack> create(@NotNull MessageContainer messages,
                                                                 @NotNull Plugin plugin,
                                                                 @NotNull InboxRouter mailRouter,
                                                                 @NotNull MailSender mailSender,
                                                                 @NotNull MailNotifier mailNotifier,
                                                                 @NotNull MailCooldown mailCooldown) {
        return Commands.literal("mail")
                .requires(source -> source.getSender().hasPermission(PERMISSION))
                .executes(context -> run(messages, context, player -> mailRouter.openInbox(player, 1)))
                .then(Commands.literal("list")
                        .executes(context -> run(messages, context, player -> mailRouter.listInChat(player, 1)))
                        .then(Commands.argument(PAGE_ARGUMENT, IntegerArgumentType.integer(1))
                                .executes(context -> run(messages, context, player -> mailRouter.listInChat(
                                        player, IntegerArgumentType.getInteger(context, PAGE_ARGUMENT))))))
                .then(Commands.literal("read")
                        .then(Commands.argument(INDEX_ARGUMENT, IntegerArgumentType.integer(1))
                                .executes(context -> run(messages, context, player -> mailRouter.readInChat(
                                        player, IntegerArgumentType.getInteger(context, INDEX_ARGUMENT))))))
                .then(Commands.literal("delete")
                        .then(Commands.argument(INDEX_ARGUMENT, IntegerArgumentType.integer(1))
                                .executes(context -> run(messages, context, player -> mailRouter.dismissInChat(
                                        player, IntegerArgumentType.getInteger(context, INDEX_ARGUMENT))))))
                .then(Commands.literal("clear")
                        .executes(context -> run(messages, context, mailRouter::clearInChat)))
                .then(sendNode(messages, plugin, mailSender, mailNotifier, mailCooldown))
                .build();
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack> sendNode(
            @NotNull MessageContainer messages, @NotNull Plugin plugin,
            @NotNull MailSender mailSender, @NotNull MailNotifier mailNotifier,
            @NotNull MailCooldown mailCooldown) {
        return Commands.literal("send")
                .requires(source -> source.getSender().hasPermission(SEND_PERMISSION))
                .then(Commands.argument(PLAYER_ARGUMENT, StringArgumentType.word())
                        .suggests((context, builder) -> {
                            Bukkit.getOnlinePlayers().forEach(p -> builder.suggest(p.getName()));
                            return builder.buildFuture();
                        })
                        .then(Commands.argument(MESSAGE_ARGUMENT, StringArgumentType.greedyString())
                                .executes(context -> send(messages, context, plugin, mailSender, mailNotifier,
                                        mailCooldown))));
    }

    /**
     * Unlike every other branch, this one accepts a non-player sender: mail is written <i>to</i> someone
     * else, so the console has a use for it even though it has no inbox of its own. A non-player sender
     * is attributed to {@link MailSender#SERVER_SENDER}.
     *
     * <p>The tag resolver is built <b>here</b>, on the command thread, rather than inside the async task:
     * it reads the sender's permissions, and Bukkit's permission state belongs to the main thread. The
     * resolved {@code TagResolver} is then just data the task closes over. The cooldown bypass is read
     * here for the same reason.
     *
     * <p>The cooldown is checked only once the mail is known to be valid, so a mistyped name does not
     * cost the sender their wait, and before it is stored, so a refused send leaves no mail and no notice.
     */
    private static int send(@NotNull MessageContainer messages,
                            @NotNull CommandContext<CommandSourceStack> context, @NotNull Plugin plugin,
                            @NotNull MailSender mailSender, @NotNull MailNotifier mailNotifier,
                            @NotNull MailCooldown mailCooldown) {
        String name = StringArgumentType.getString(context, PLAYER_ARGUMENT);
        String message = StringArgumentType.getString(context, MESSAGE_ARGUMENT);
        CommandSender sender = context.getSource().getSender();
        UUID senderId = sender instanceof Player player ? player.getUniqueId() : MailSender.SERVER_SENDER;
        String senderName = sender instanceof Player player ? player.getName() : MailSender.SERVER_NAME;
        TagResolver allowedTags = MailFormatting.resolverFor(sender::hasPermission);
        boolean bypassCooldown = sender.hasPermission(BYPASS_COOLDOWN_PERMISSION);

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            MailRecipients.Result result = MailRecipients.resolve(name, message,
                    MailCommand::resolveRecipient, raw -> MailFormatting.sanitize(raw, allowedTags));
            switch (result) {
                case MailRecipients.Result.Ok ok -> {
                    Duration wait = bypassCooldown ? Duration.ZERO : mailCooldown.tryAcquire(senderId);
                    if (!wait.isZero()) {
                        long seconds = MailCooldown.secondsRoundedUp(wait);
                        sender.sendMessage(seconds == 1
                                ? messages.messageFor(MessageKeys.MAIL_SEND_COOLDOWN_ONE)
                                : messages.messageFor(MessageKeys.MAIL_SEND_COOLDOWN,
                                        MessageContainer.value("seconds", String.valueOf(seconds))));
                        return;
                    }
                    mailSender.send(senderId, senderName, ok.recipient(), ok.message());
                    sender.sendMessage(messages.messageFor(MessageKeys.MAIL_SENT,
                            MessageContainer.value("recipient", name)));
                    // Unconditional: Discord DM reaches the recipient whether or not they're online, and
                    // MailNotifier already resolves what can reach them.
                    mailNotifier.notifyArrival(ok.recipient(), senderName, ok.message());
                }
                // value() throughout: a player name is arbitrary text, and a '<' in one must not
                // open a tag in a message the recipient never consented to.
                case MailRecipients.Result.UnknownPlayer unknown -> sender.sendMessage(
                        messages.messageFor(MessageKeys.MAIL_UNKNOWN_PLAYER,
                                MessageContainer.value("name", unknown.name())));
                case MailRecipients.Result.BlankMessage ignored -> sender.sendMessage(
                        messages.messageFor(MessageKeys.MAIL_BLANK_MESSAGE));
                case MailRecipients.Result.MessageTooLong tooLong -> sender.sendMessage(
                        messages.messageFor(MessageKeys.MAIL_MESSAGE_TOO_LONG,
                                MessageContainer.value("max", String.valueOf(tooLong.maxLength()))));
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    /**
     * An online player by name first; otherwise {@code Bukkit.getOfflinePlayer(name)}, accepted only
     * when {@code hasPlayedBefore()} is true; otherwise unknown. The {@code hasPlayedBefore} check is
     * essential — {@code getOfflinePlayer(String)} fabricates a UUID for any string, so without it a
     * typo would silently mail a player who cannot exist.
     */
    private static UUID resolveRecipient(@NotNull String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) {
            return online.getUniqueId();
        }
        OfflinePlayer offline = Bukkit.getOfflinePlayer(name);
        return offline.hasPlayedBefore() ? offline.getUniqueId() : null;
    }

    private static int run(@NotNull MessageContainer messages,
                           @NotNull CommandContext<CommandSourceStack> context,
                           @NotNull Consumer<Player> action) {
        CommandSender sender = context.getSource().getSender();
        if (!(sender instanceof Player player)) {
            sender.sendMessage(messages.messageFor(MessageKeys.MAIL_PLAYERS_ONLY));
            return 0;
        }
        action.accept(player);
        return Command.SINGLE_SUCCESS;
    }
}
