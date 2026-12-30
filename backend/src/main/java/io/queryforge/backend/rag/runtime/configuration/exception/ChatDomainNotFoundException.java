package io.queryforge.backend.rag.runtime.configuration.exception;

import java.util.UUID;

/** Still an IllegalArgumentException, so the settings APIs keep answering 400. */
public class ChatDomainNotFoundException extends IllegalArgumentException {

    public ChatDomainNotFoundException(UUID domainId) {
        super("active domain not found: " + domainId);
    }
}
