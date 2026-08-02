package dev.tape.engine.narrative;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * The cache key: a hash of everything that would make a reused narrative wrong.
 *
 * <p>The brief says to hash the evidence payload. This hashes the <em>rendered prompt</em>, which
 * is a strict superset of it, and the extra is deliberate:
 *
 * <ul>
 *   <li>{@link PromptBuilder} is a pure function of the request, so every field of the evidence
 *       payload is inside the prompt bytes -- hashing the prompt hashes the payload.
 *   <li>It also covers the surrounding book state. Two alerts with identical evidence in different
 *       books deserve different sentences, and a payload-only key would serve one the other's.
 *   <li>It also covers the model and the system prompt. A narrative written by the cheap model is
 *       not interchangeable with one the frontier model would have written, and re-serving it
 *       under a frontier routing decision would put a model's name against text it never produced.
 *   <li>It changes when the system prompt changes, which is what stops a prompt fix being
 *       invisible behind a warm cache.
 * </ul>
 *
 * <p>SHA-256, hex, lower case. Not for security -- it is a cache key -- but for the collision
 * resistance, since a collision here silently attributes one alert's explanation to another.
 */
public final class EvidenceDigest {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * NUL joins the fields. None of them can contain one -- the model fields are validated
     * non-blank identifiers and the prompts are generated from numbers, enum names and detector
     * summaries -- so the concatenation is unambiguous. Joining on a character that <em>can</em>
     * appear would let two different field splits produce identical bytes, which is two alerts
     * silently sharing a cache key.
     */
    private static final char SEPARATOR = '\0';

    private EvidenceDigest() {}

    /** The digest of a request as it will actually be sent. */
    public static String of(CompletionRequest request) {
        return of(request.model().provider()
                + SEPARATOR
                + request.model().modelId()
                + SEPARATOR
                + request.system()
                + SEPARATOR
                + request.userPrompt());
    }

    static String of(String canonical) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // Every JVM ships SHA-256; this branch means the platform is not a JVM.
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
        byte[] bytes = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
        }
        return hex.toString();
    }
}
