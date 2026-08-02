package dev.tape.engine.api;

import dev.tape.engine.replay.ReplayCommand;
import dev.tape.engine.replay.ReplayConfig;
import java.util.Locale;

/**
 * The body of {@code POST /api/replay/{sessionId}/command}.
 *
 * <p>Flat, with one field per command that needs an argument, rather than a polymorphic shape.
 * Five commands with at most one parameter each do not earn a type discriminator, and a flat record
 * gives a caller who sends {@code {"command":"seek"}} with no timestamp an error naming the field
 * rather than a deserialization failure naming a subtype.
 *
 * <p>The boxed types are the point: {@code null} means "not sent", which is different from
 * {@code 0}. A {@code seek} to timestamp zero and a {@code seek} with no timestamp are not the
 * same request.
 *
 * @param command one of {@code play}, {@code pause}, {@code seek}, {@code setSpeed}, {@code step}.
 *     Case-insensitive.
 * @param timestampNanos target position for {@code seek}, nanoseconds after midnight.
 * @param speed rate for {@code setSpeed}, session seconds per wall-clock second.
 * @param messages how many messages for {@code step}.
 */
public record ReplayCommandRequest(String command, Long timestampNanos, Double speed, Integer messages) {

    /**
     * Validates and converts.
     *
     * @throws IllegalArgumentException with a message meant for a human, since it becomes the body
     *     of a 400.
     */
    public ReplayCommand toCommand(ReplayConfig config) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("command is required: play, pause, seek, setSpeed or step");
        }
        return switch (command.toLowerCase(Locale.ROOT)) {
            case "play" -> new ReplayCommand.Play();
            case "pause" -> new ReplayCommand.Pause();
            case "seek" -> new ReplayCommand.Seek(required(timestampNanos, "timestampNanos", "seek"));
            case "setspeed" ->
                new ReplayCommand.SetSpeed(config.requireSpeedInRange(required(speed, "speed", "setSpeed")));
            case "step" -> new ReplayCommand.Step(required(messages, "messages", "step"));
            default ->
                throw new IllegalArgumentException(
                        "unknown command: " + command + ". Expected play, pause, seek, setSpeed or step");
        };
    }

    private static <T> T required(T value, String field, String forCommand) {
        if (value == null) {
            throw new IllegalArgumentException(field + " is required for the " + forCommand + " command");
        }
        return value;
    }
}
