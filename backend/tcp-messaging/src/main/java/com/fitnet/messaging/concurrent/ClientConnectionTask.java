package com.fitnet.messaging.concurrent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Reads one client independently on an executor-managed worker thread. */
final class ClientConnectionTask implements Runnable {
    private final Socket socket;
    private final Runnable onDisconnect;

    ClientConnectionTask(Socket socket, Runnable onDisconnect) {
        this.socket = Objects.requireNonNull(socket, "socket");
        this.onDisconnect = Objects.requireNonNull(onDisconnect, "onDisconnect");
    }

    @Override
    public void run() {
        try (socket;
             BufferedReader input = new BufferedReader(new InputStreamReader(
                     socket.getInputStream(), StandardCharsets.UTF_8))) {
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
            onDisconnect.run();
        }
    }
}
