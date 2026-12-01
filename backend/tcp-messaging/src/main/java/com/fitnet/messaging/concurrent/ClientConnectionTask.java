package com.fitnet.messaging.concurrent;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Reads one client independently on an executor-managed worker thread. */
final class ClientConnectionTask implements Runnable, AutoCloseable {
    private static final String JOIN_PREFIX = "JOIN|";
    private static final String CHAT_PREFIX = "CHAT|";
    private static final String QUIT_COMMAND = "QUIT";
    static final int MAX_COMMAND_CHARACTERS = 8 * 1024;

    private final Socket socket;
    private final ClientRegistry registry;
    private final MessageBroadcaster broadcaster;
    private final Runnable onDisconnect;
    private String username;
    private BufferedWriter output;

    ClientConnectionTask(Socket socket, ClientRegistry registry,
                         MessageBroadcaster broadcaster, Runnable onDisconnect) {
        this.socket = Objects.requireNonNull(socket, "socket");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.broadcaster = Objects.requireNonNull(broadcaster, "broadcaster");
        this.onDisconnect = Objects.requireNonNull(onDisconnect, "onDisconnect");
    }

    @Override
    public void run() {
        try (socket;
             BufferedReader input = new BufferedReader(new InputStreamReader(
                     socket.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter clientOutput = new BufferedWriter(new OutputStreamWriter(
                     socket.getOutputStream(), StandardCharsets.UTF_8))) {
            output = clientOutput;
            if (!register(input.readLine())) {
                return;
            }
            log("connected");
            String command;
            while ((command = input.readLine()) != null) {
                if (!processCommand(command)) {
                    break;
                }
            }
        } catch (IOException error) {
            if (!socket.isClosed()) {
                System.err.println("Client connection failed: " + error.getMessage());
            }
        } finally {
            registry.unregister(username, this);
            if (username != null) {
                log("disconnected");
            }
            onDisconnect.run();
        }
    }

    private boolean register(String joinCommand) {
        if (joinCommand == null) {
            return false;
        }
        if (joinCommand.length() > MAX_COMMAND_CHARACTERS) {
            sendMessage("ERROR|COMMAND_TOO_LARGE");
            return false;
        }
        if (!joinCommand.startsWith(JOIN_PREFIX)) {
            sendMessage("ERROR|JOIN_REQUIRED");
            return false;
        }
        String requestedUsername = joinCommand.substring(JOIN_PREFIX.length()).trim();
        if (!isValidUsername(requestedUsername)) {
            sendMessage("ERROR|INVALID_USERNAME");
            return false;
        }
        if (!registry.register(requestedUsername, this)) {
            sendMessage("ERROR|USERNAME_TAKEN");
            return false;
        }
        username = requestedUsername;
        return true;
    }

    private static boolean isValidUsername(String username) {
        return username.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,31}");
    }

    private void log(String event) {
        System.out.printf("[%s] %s %s%n",
                Thread.currentThread().getName(), username, event);
    }

    private boolean processCommand(String command) {
        if (command.length() > MAX_COMMAND_CHARACTERS) {
            sendMessage("ERROR|COMMAND_TOO_LARGE");
        } else if (QUIT_COMMAND.equals(command)) {
            return false;
        } else if (command.startsWith(CHAT_PREFIX)) {
            String content = command.substring(CHAT_PREFIX.length());
            if (content.isBlank()) {
                sendMessage("ERROR|EMPTY_MESSAGE");
            } else {
                broadcaster.broadcastChat(username, content);
            }
        } else {
            sendMessage("ERROR|UNKNOWN_COMMAND");
        }
        return true;
    }

    synchronized void sendMessage(String message) {
        if (output == null || socket.isClosed()) {
            return;
        }
        try {
            output.write(message);
            output.newLine();
            output.flush();
        } catch (IOException error) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // The connection is already unavailable.
            }
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The connection is already closed.
        }
    }
}
