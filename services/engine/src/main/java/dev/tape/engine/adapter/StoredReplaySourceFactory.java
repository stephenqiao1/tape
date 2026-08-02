package dev.tape.engine.adapter;

import dev.tape.engine.model.SessionRef;
import dev.tape.engine.port.MessageStore;
import dev.tape.engine.port.ReplaySource;
import dev.tape.engine.port.ReplaySourceFactory;
import dev.tape.engine.service.SeekService;

/** Opens {@link StoredReplaySource}s over the ingested sessions in Postgres. */
public final class StoredReplaySourceFactory implements ReplaySourceFactory {

    private final MessageStore messages;
    private final SeekService seekService;

    public StoredReplaySourceFactory(MessageStore messages, SeekService seekService) {
        this.messages = messages;
        this.seekService = seekService;
    }

    @Override
    public ReplaySource open(SessionRef session) {
        return new StoredReplaySource(messages, seekService, session);
    }
}
