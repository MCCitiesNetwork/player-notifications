package io.github.md5sha256.playernotifications.discord;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes {@code deliveries-suspended} in {@code discord.yml} by rewriting that one line.
 *
 * <p>The exception to "config files are never rewritten": the suspension must survive a restart, and the
 * user chose the config file as the place an operator can see and change it. Only the one line is
 * touched — re-serialising the whole node through Configurate would strip every comment in the file,
 * because its YAML loader does not keep them. A file from before the key existed gets it appended.
 *
 * <p>Written through a temporary file and a move, so a crash mid-write cannot leave a truncated config.
 */
public final class YamlLineSuspensionFlag implements DiscordSuspensionFlag {

    static final String KEY = "deliveries-suspended";

    /** The top-level key, its value, and any trailing comment, which is kept. */
    private static final Pattern LINE = Pattern.compile(
            "^" + KEY + ":[ \\t]*[^#\\r\\n]*?([ \\t]*#[^\\r\\n]*)?$", Pattern.MULTILINE);

    private final Path file;

    public YamlLineSuspensionFlag(@NotNull Path file) {
        this.file = file;
    }

    @Override
    public synchronized void write(boolean suspended) throws IOException {
        String content = Files.exists(this.file) ? Files.readString(this.file, StandardCharsets.UTF_8) : "";
        String line = KEY + ": " + suspended;

        Matcher matcher = LINE.matcher(content);
        String updated;
        if (matcher.find()) {
            String comment = matcher.group(1) == null ? "" : matcher.group(1);
            updated = content.substring(0, matcher.start()) + line + comment + content.substring(matcher.end());
        } else {
            String newline = content.contains("\r\n") ? "\r\n" : "\n";
            String separator = content.isEmpty() || content.endsWith("\n") ? "" : newline;
            updated = content + separator + newline
                    + "# Written by the plugin when Discord DMs are suspended and when an operator re-enables them"
                    + newline + "# with /notifications discord enable." + newline
                    + line + newline;
        }
        if (updated.equals(content)) {
            return;
        }

        Path temporary = this.file.resolveSibling(this.file.getFileName() + ".tmp");
        Files.writeString(temporary, updated, StandardCharsets.UTF_8);
        try {
            Files.move(temporary, this.file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, this.file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
