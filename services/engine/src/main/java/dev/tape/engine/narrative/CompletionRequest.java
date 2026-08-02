package dev.tape.engine.narrative;

import java.util.Objects;

/**
 * One prompt, addressed to one model.
 *
 * <p>Two messages and nothing else: no tools, no conversation history, no images. A narrative is a
 * single-shot rendering of a payload the caller already holds, and every capability not in this
 * record is a capability the narrative layer cannot reach for.
 *
 * @param model which model to ask, and at what prices the answer will be costed.
 * @param system the standing instructions, including the refusal to speculate about intent.
 * @param userPrompt the alert, its evidence and the surrounding book.
 */
public record CompletionRequest(ModelSpec model, String system, String userPrompt) {

    public CompletionRequest {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(system, "system");
        Objects.requireNonNull(userPrompt, "userPrompt");
        if (userPrompt.isBlank()) {
            throw new IllegalArgumentException("userPrompt must not be blank");
        }
    }
}
