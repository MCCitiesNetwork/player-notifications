package io.github.md5sha256.playernotifications.discord;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

class YamlLineSuspensionFlagTest {

    private static final String CONFIG = """
            # The bot token.
            bot-token: "abc"

            # Written by the plugin.
            deliveries-suspended: false

            # Trailing comment.
            dm-limit-global-per-minute: 120
            """;

    @TempDir
    Path dir;

    private Path file(String content) throws Exception {
        Path file = this.dir.resolve("discord.yml");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static String read(Path file) throws Exception {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("only the deliveries-suspended line changes; every comment and other key stays")
    void flipsOnlyThatLine() throws Exception {
        Path file = file(CONFIG);

        new YamlLineSuspensionFlag(file).write(true);

        Assertions.assertEquals(CONFIG.replace("deliveries-suspended: false", "deliveries-suspended: true"),
                read(file));
    }

    @Test
    @DisplayName("writing false turns it back off")
    void writesFalse() throws Exception {
        Path file = file(CONFIG.replace("deliveries-suspended: false", "deliveries-suspended: true"));

        new YamlLineSuspensionFlag(file).write(false);

        Assertions.assertEquals(CONFIG, read(file));
    }

    @Test
    @DisplayName("Windows line endings survive")
    void keepsCrlf() throws Exception {
        String crlf = CONFIG.replace("\n", "\r\n");
        Path file = file(crlf);

        new YamlLineSuspensionFlag(file).write(true);

        Assertions.assertEquals(crlf.replace("deliveries-suspended: false", "deliveries-suspended: true"),
                read(file));
    }

    @Test
    @DisplayName("a trailing comment on the line, odd spacing and an odd value are handled")
    void keepsAnInlineComment() throws Exception {
        Path file = file("a: 1\ndeliveries-suspended:   'no'   # hand-edited\nb: 2\n");

        new YamlLineSuspensionFlag(file).write(true);

        Assertions.assertEquals("a: 1\ndeliveries-suspended: true   # hand-edited\nb: 2\n", read(file));
    }

    @Test
    @DisplayName("a file from before the key existed gets it appended, with a comment")
    void appendsAnAbsentKey() throws Exception {
        Path file = file("bot-token: \"abc\"\n");

        new YamlLineSuspensionFlag(file).write(true);

        String written = read(file);
        Assertions.assertTrue(written.startsWith("bot-token: \"abc\"\n"), written);
        Assertions.assertTrue(written.endsWith("deliveries-suspended: true\n"), written);
        Assertions.assertTrue(written.contains("\n# "), "appended with an explanation: " + written);
    }

    @Test
    @DisplayName("a file with no final newline still gets the key on a line of its own")
    void appendsAfterAMissingFinalNewline() throws Exception {
        Path file = file("bot-token: \"abc\"");

        new YamlLineSuspensionFlag(file).write(true);

        String written = read(file);
        Assertions.assertTrue(written.startsWith("bot-token: \"abc\"\n"), written);
        Assertions.assertTrue(written.endsWith("\ndeliveries-suspended: true\n"), written);
    }

    @Test
    @DisplayName("writing the same value twice changes nothing the second time")
    void idempotent() throws Exception {
        Path file = file(CONFIG);
        YamlLineSuspensionFlag flag = new YamlLineSuspensionFlag(file);

        flag.write(true);
        String once = read(file);
        flag.write(true);

        Assertions.assertEquals(once, read(file));
    }

    @Test
    @DisplayName("a key that merely ends in deliveries-suspended is not touched")
    void matchesOnlyTheTopLevelKey() throws Exception {
        Path file = file("nested:\n  deliveries-suspended: false\ndeliveries-suspended: false\n");

        new YamlLineSuspensionFlag(file).write(true);

        Assertions.assertEquals("nested:\n  deliveries-suspended: false\ndeliveries-suspended: true\n", read(file));
    }
}
