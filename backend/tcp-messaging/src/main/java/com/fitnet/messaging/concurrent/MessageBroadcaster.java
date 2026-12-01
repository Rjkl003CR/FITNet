package com.fitnet.messaging.concurrent;

import java.util.Objects;

/** Broadcasts complete messages without holding a registry-wide network lock. */
final class MessageBroadcaster {
    private final ClientRegistry registry;

    MessageBroadcaster(ClientRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    void broadcastChat(String sender, String content) {
        String message = "CHAT|" + sender + "|" + content;
        for (ClientConnectionTask client : registry.clients()) {
            client.sendMessage(message);
        }
    }
}
