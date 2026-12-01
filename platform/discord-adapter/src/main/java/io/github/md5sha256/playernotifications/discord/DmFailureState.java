package io.github.md5sha256.playernotifications.discord;

/**
 * How things stand with DMing one Discord user: how many sends in a row Discord has refused as
 * undeliverable, and whether the bot has stopped trying.
 *
 * @param consecutiveFailures permanent refusals since the last delivered DM (or since a resume, which
 *                            starts the count one short of the limit)
 * @param paused              whether DMs to this user are paused until the player resumes them
 */
public record DmFailureState(int consecutiveFailures, boolean paused) {

    /** A user the bot has never failed to reach, or has reached since. */
    public static final DmFailureState CLEAN = new DmFailureState(0, false);
}
