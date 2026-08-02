package dev.tape.engine.api;

import dev.tape.engine.replay.ReplayCommand;
import dev.tape.engine.replay.ReplayConfig;
import dev.tape.engine.replay.StateFrame;
import dev.tape.engine.transport.ReplayRegistry;
import dev.tape.engine.transport.ReplayRunner;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Playback control for a replay that is already connected over a WebSocket.
 *
 * <p>A socket is not addressable from an HTTP request, so a replay is named on connect and the name
 * goes out in its first STATE frame. That id is what {@code {sessionId}} here refers to.
 *
 * <p><b>202, not 200.</b> A command is queued and applied by the replay's own tick thread -- the
 * session is single-writer and an HTTP thread does not get to reach into it. So the response
 * carries the state as it was when the command was accepted, and the authoritative result arrives
 * moments later as a STATE frame on the socket. Pretending otherwise would mean either blocking the
 * caller for up to a tick or lying about what has already happened.
 */
@RestController
@RequestMapping("/api/replay")
public final class ReplayCommandController {

    private final ReplayRegistry registry;
    private final ReplayConfig config;

    public ReplayCommandController(ReplayRegistry registry, ReplayConfig config) {
        this.registry = registry;
        this.config = config;
    }

    /**
     * Queues a command.
     *
     * @return 202 with the replay's state at the moment of acceptance.
     */
    @PostMapping(
            path = "/{sessionId}/command",
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ReplayStateView> command(
            @PathVariable String sessionId, @RequestBody ReplayCommandRequest request) {
        ReplayRunner runner = require(sessionId);

        ReplayCommand command;
        try {
            command = request.toCommand(config);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        if (!runner.submit(command)) {
            throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "replay " + sessionId + " already has a full command queue; it is being commanded faster than"
                            + " it ticks");
        }
        return ResponseEntity.accepted().body(view(runner));
    }

    /** The replay's current state, for a caller not reading the socket. */
    @GetMapping(path = "/{sessionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ReplayStateView state(@PathVariable String sessionId) {
        return view(require(sessionId));
    }

    private ReplayRunner require(String sessionId) {
        return registry.find(sessionId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "no replay " + sessionId + "; it was never opened, or its connection has closed"));
    }

    private static ReplayStateView view(ReplayRunner runner) {
        StateFrame state = runner.lastState();
        if (state == null) {
            // The runner is registered only after its opening frames are produced, so this is a
            // replay that terminated between the lookup and now.
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "replay " + runner.sessionId() + " closed before it reported a state");
        }
        return ReplayStateView.of(state);
    }
}
