package com.fitnet.messaging.concurrent;

import org.junit.jupiter.api.Test;

import java.net.Socket;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientRegistryTest {
    @Test
    void allowsOnlyOneConcurrentRegistrationForUsername() throws Exception {
        ClientRegistry registry = new ClientRegistry();
        MessageBroadcaster broadcaster = new MessageBroadcaster(registry);
        int attempts = 20;
        CountDownLatch ready = new CountDownLatch(attempts);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successfulRegistrations = new AtomicInteger();

        try (ExecutorService executor = Executors.newFixedThreadPool(attempts)) {
            for (int index = 0; index < attempts; index++) {
                ClientConnectionTask candidate = new ClientConnectionTask(
                        new Socket(), registry, broadcaster, () -> { });
                executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    if (registry.register("same-user", candidate)) {
                        successfulRegistrations.incrementAndGet();
                    }
                    return null;
                });
            }

            assertTrue(ready.await(2, TimeUnit.SECONDS));
            start.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        }

        assertEquals(1, successfulRegistrations.get());
        assertEquals(1, registry.size());
        assertTrue(registry.contains("same-user"));
        assertEquals(Set.of("same-user"), registry.usernames());
    }

    @Test
    void unregisterDoesNotRemoveAReplacementClient() {
        ClientRegistry registry = new ClientRegistry();
        MessageBroadcaster broadcaster = new MessageBroadcaster(registry);
        ClientConnectionTask original = new ClientConnectionTask(
                new Socket(), registry, broadcaster, () -> { });
        ClientConnectionTask replacement = new ClientConnectionTask(
                new Socket(), registry, broadcaster, () -> { });

        assertTrue(registry.register("student", original));
        assertFalse(registry.register("student", replacement));
        registry.unregister("student", replacement);

        assertTrue(registry.contains("student"));
        assertEquals(1, registry.size());
    }
}
