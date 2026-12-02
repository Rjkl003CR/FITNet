package com.fitnet.messaging.concurrent;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Thread-safe registry of authenticated messaging clients. */
public final class ClientRegistry {
    private final ConcurrentMap<String, ClientConnectionTask> clients =
            new ConcurrentHashMap<>();

    boolean register(String username, ClientConnectionTask client) {
        return clients.putIfAbsent(username, client) == null;
    }

    void unregister(String username, ClientConnectionTask client) {
        if (username != null) {
            clients.remove(username, client);
        }
    }

    public boolean contains(String username) {
        return clients.containsKey(username);
    }

    public int size() {
        return clients.size();
    }

    /** Returns an immutable snapshot that is safe for callers to iterate. */
    public Set<String> usernames() {
        return Set.copyOf(clients.keySet());
    }

    Set<ClientConnectionTask> clients() {
        return Set.copyOf(clients.values());
    }
}
