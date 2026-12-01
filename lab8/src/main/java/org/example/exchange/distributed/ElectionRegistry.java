package org.example.exchange.distributed;

import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.retry.ExponentialBackoffRetry;
import org.apache.zookeeper.CreateMode;
import org.apache.zookeeper.KeeperException;
import org.apache.zookeeper.Watcher;
import org.apache.zookeeper.data.Stat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public final class ElectionRegistry implements AutoCloseable {
    private final CuratorFramework client;
    private final String root;

    public record Candidate(String path, String worker, long session) {
    }

    public ElectionRegistry(String address, String root) throws Exception {
        this.root = root;
        client = CuratorFrameworkFactory.builder()
                .connectString(address)
                .sessionTimeoutMs(8000)
                .connectionTimeoutMs(3000)
                .retryPolicy(new ExponentialBackoffRetry(100, 2))
                .build();
        client.start();
        try {
            if (!client.blockUntilConnected(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("ZooKeeper is unavailable");
            }
            ensure(root);
        } catch (Exception failure) {
            client.close();
            throw failure;
        }
    }

    public static String key(String base, String quote) {
        return encode(base) + "." + encode(quote);
    }

    private static String encode(String currency) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                currency.trim().toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    private void ensure(String path) throws Exception {
        try {
            client.create().creatingParentsIfNeeded().withMode(CreateMode.PERSISTENT).forPath(path, new byte[0]);
        } catch (KeeperException.NodeExistsException ignored) {
        }
    }

    public String register(String base, String quote) throws Exception {
        String key = key(base, quote);
        ensure(root + "/" + key);
        return key;
    }

    public List<String> keys(Watcher watcher) throws Exception {
        return client.getChildren().usingWatcher(watcher).forPath(root);
    }

    public String vote(String key, String worker) throws Exception {
        return client.create().withProtection().withMode(CreateMode.EPHEMERAL_SEQUENTIAL)
                .forPath(root + "/" + key + "/candidate-", worker.getBytes(StandardCharsets.UTF_8));
    }

    public boolean exists(String path) throws Exception {
        return client.checkExists().forPath(path) != null;
    }

    public void withdraw(String path) throws Exception {
        try {
            client.delete().forPath(path);
        } catch (KeeperException.NoNodeException ignored) {
        }
    }

    public static long sequence(String node) {
        return Long.parseLong(node.substring(node.length() - 10));
    }

    public Candidate leader(String key) throws Exception {
        String path = root + "/" + key;
        for (int attempt = 0; attempt < 3; attempt++) {
            List<String> children;
            try {
                children = client.getChildren().forPath(path);
            } catch (KeeperException.NoNodeException missing) {
                return null;
            }
            String first = children.stream().filter(name -> name.contains("candidate-"))
                    .min(Comparator.comparingLong(ElectionRegistry::sequence)).orElse(null);
            if (first == null) return null;
            String candidatePath = path + "/" + first;
            try {
                Stat stat = new Stat();
                byte[] data = client.getData().storingStatIn(stat).forPath(candidatePath);
                return new Candidate(candidatePath, new String(data, StandardCharsets.UTF_8), stat.getEphemeralOwner());
            } catch (KeeperException.NoNodeException ignored) {
            }
        }
        return null;
    }

    public Candidate awaitLeader(String base, String quote, Duration timeout) throws Exception {
        String key = register(base, quote);
        long deadline = System.nanoTime() + timeout.toNanos();
        do {
            Candidate candidate = leader(key);
            if (candidate != null) return candidate;
            Thread.sleep(40);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("No available business server for " + base + "/" + quote);
    }

    public boolean connected() {
        return client.getZookeeperClient().isConnected();
    }

    public boolean owns(Candidate candidate, String worker) throws Exception {
        return connected() && candidate != null && worker.equals(candidate.worker())
                && client.getZookeeperClient().getZooKeeper().getSessionId() == candidate.session();
    }

    @Override
    public void close() {
        client.close();
    }
}
