package org.example.exchange.distributed;

import org.apache.zookeeper.Watcher;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class ElectionService implements AutoCloseable {
    private final ElectionRegistry registry;
    private final String worker;
    private final int capacity;
    private final Map<String, String> candidates = new HashMap<>();
    private final Map<String, String> attempted = new HashMap<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong votes = new AtomicLong();
    private final Watcher watcher = event -> {
        if (!closed.get() && event.getType() == Watcher.Event.EventType.NodeChildrenChanged) {
            try {
                executor.execute(this::refresh);
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }
    };

    public ElectionService(String address, String root, String worker, int capacity) throws Exception {
        if (capacity < 0 || worker.isBlank()) throw new IllegalArgumentException("Invalid worker capacity or name");
        this.worker = worker;
        this.capacity = capacity;
        registry = new ElectionRegistry(address, root);
        executor.scheduleWithFixedDelay(this::refresh, 0, 200, TimeUnit.MILLISECONDS);
    }

    private void refresh() {
        if (closed.get() || !registry.connected()) return;
        try {
            var keys = registry.keys(watcher);
            for (String key : java.util.List.copyOf(candidates.keySet())) {
                String own = candidates.get(key);
                if (!registry.exists(own)) {
                    candidates.remove(key);
                    continue;
                }
                var leader = registry.leader(key);
                if (leader != null && !own.equals(leader.path())) {
                    registry.withdraw(own);
                    candidates.remove(key);
                    attempted.put(key, leader.path());
                }
            }

            for (String key : keys) {
                if (candidates.containsKey(key) || candidates.size() >= capacity) continue;
                var leader = registry.leader(key);
                if (leader != null && leader.path().equals(attempted.get(key))) continue;
                String own = registry.vote(key, worker);
                votes.incrementAndGet();
                candidates.put(key, own);

                leader = registry.leader(key);
                if (leader != null && !own.equals(leader.path())) {
                    registry.withdraw(own);
                    candidates.remove(key);
                    attempted.put(key, leader.path());
                } else if (leader != null) {
                    System.out.println("Election won: " + worker + " " + key);
                }
            }
        } catch (Exception failure) {
            if (!closed.get()) System.err.println("Election refresh: " + failure.getMessage());
        }
    }

    public boolean owns(String base, String quote) throws Exception {
        return registry.owns(registry.leader(ElectionRegistry.key(base, quote)), worker);
    }

    public long votesCast() {
        return votes.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdownNow();
            registry.close();
        }
    }
}
