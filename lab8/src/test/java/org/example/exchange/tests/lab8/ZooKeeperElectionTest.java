package org.example.exchange.tests.lab8;

import org.example.exchange.distributed.ElectionRegistry;
import org.example.exchange.distributed.ElectionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "ZOOKEEPER_HOST", matches = ".+")
class ZooKeeperElectionTest {
    @Test
    void availableWorkersVoteAndFullWorkersAbstain() throws Exception {
        String address = System.getenv("ZOOKEEPER_HOST");
        String root = "/test-elections/" + UUID.randomUUID();

        try (ElectionRegistry registry = new ElectionRegistry(address, root);
             ElectionService first = new ElectionService(address, root, "first", 1);
             ElectionService unavailable = new ElectionService(address, root, "unavailable", 0)) {

            var initial = registry.awaitLeader("EUR", "USD", Duration.ofSeconds(8));
            assertEquals("first", initial.worker());
            assertEquals(initial.path(), registry.awaitLeader("eur", "usd", Duration.ofSeconds(2)).path());
            assertTrue(first.owns("EUR", "USD"));
            assertFalse(unavailable.owns("EUR", "USD"));

            assertThrows(IllegalStateException.class,
                    () -> registry.awaitLeader("GBP", "USD", Duration.ofMillis(600)));
            assertEquals(1, first.votesCast());
            assertEquals(0, unavailable.votesCast());

            try (ElectionService second = new ElectionService(address, root, "second", 2)) {
                var other = registry.awaitLeader("GBP", "USD", Duration.ofSeconds(8));
                assertEquals("second", other.worker());
                assertEquals(initial.path(), registry.leader(ElectionRegistry.key("EUR", "USD")).path());
                assertTrue(second.owns("GBP", "USD"));
                assertFalse(second.owns("EUR", "USD"));

                first.close();
                var replacement = registry.awaitLeader("EUR", "USD", Duration.ofSeconds(10));
                assertEquals("second", replacement.worker());
                assertNotEquals(initial.path(), replacement.path());
                assertTrue(second.owns("EUR", "USD"));
                assertEquals(0, unavailable.votesCast());
            }
        }
    }
}
