package com.fitnet.messaging.concurrent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Reads one client independently on an executor-managed worker thread. */
final class ClientConnectionTask implements Runnable {
    private static final String JOIN_PREFIX = "JOIN|";

    private final Socket socket;
    private final ClientRegistry registry;
    private final Runnable onDisconnect;
    private String username;

    ClientConnectionTask(Socket socket, ClientRegistry registry, Runnable onDisconnect) {
        this.socket = Objects.requireNonNull(socket, "socket");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.onDisconnect = Objects.requireNonNull(onDisconnect, "onDisconnect");
    }

    @Override
    public void run() {
        try (socket;
             BufferedReader input = new BufferedReader(new InputStreamReader(
                     socket.getInputStream(), StandardCharsets.UTF_8))) {
            if (!register(input.readLine())) {
                return;
            }
            // Protocol parsing and broadcasting are deliberately introduced in
            // later phases. For now, each worker independently consumes lines.
            while (input.readLine() != null) {
                // Keep serving this client until it disconnects.
            }
        } catch (IOException error) {
            if (!socket.isClosed()) {
                System.err.println("Client connection failed: " + error.getMessage());
            }
        } finally {
            registry.unregister(username, this);
            onDisconnect.run();
        }
    }

    private boolean register(String joinCommand) {
        if (joinCommand == null || !joinCommand.startsWith(JOIN_PREFIX)) {
            return false;
        }
        String requestedUsername = joinCommand.substring(JOIN_PREFIX.length()).trim();
        if (!isValidUsername(requestedUsername) || !registry.register(requestedUsername, this)) {
            return false;
        }
        username = requestedUsername;
        return true;
    }

    private static boolean isValidUsername(String username) {
        return username.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,31}");
    }
}
