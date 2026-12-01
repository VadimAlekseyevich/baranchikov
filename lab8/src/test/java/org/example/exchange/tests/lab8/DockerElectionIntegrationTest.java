package org.example.exchange.tests.lab8;

import org.example.exchange.distributed.ElectionRegistry;
import org.example.exchange.distributed.ShardRouting;
import org.example.exchange.distributed.Wire;
import org.example.exchange.model.CurrencyPair;
import org.example.exchange.model.OrderSide;
import org.example.exchange.udp.UdpExchangeClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "ZOOKEEPER_HOST", matches = ".+")
class DockerElectionIntegrationTest {
    @Test
    void facadeUsesTheElectedWorkerAndDataRemainsInTheCorrectShard() throws Exception {
        CurrencyPair pair = new CurrencyPair("V" + UUID.randomUUID().toString().substring(0, 8), "USD");
        String clientId = "election-" + UUID.randomUUID();
        try (ElectionRegistry registry = new ElectionRegistry(System.getenv("ZOOKEEPER_HOST"), "/exchange/elections");
             UdpExchangeClient client = new UdpExchangeClient(
                     new InetSocketAddress(System.getenv("EXCHANGE_HOST"), 9000), Duration.ofSeconds(5))) {
            awaitReady(client, pair);
            String key = ElectionRegistry.key(pair.base(), pair.quote());
            var winner = registry.leader(key);
            assertNotNull(winner);
            var order = client.placeOrder(clientId, pair, OrderSide.BUY, new BigDecimal("4"), new BigDecimal("2"));
            assertEquals(winner.path(), registry.leader(key).path());
            assertEquals(order.id(), client.getOpenOrders(pair).getFirst().id());

            var request = Wire.packet("OPEN_ORDERS").setBase(pair.base()).setQuote(pair.quote()).build();
            for (String worker : List.of("business-0", "business-1", "business-2")) {
                if (worker.equals(winner.worker())) {
                    assertEquals(1, Wire.call(worker, 9101, request).getItemsCount());
                } else {
                    assertThrows(IllegalStateException.class, () -> Wire.call(worker, 9101, request));
                }
            }

            int shard = ShardRouting.index(pair.base(), pair.quote(), 3);
            for (int i = 0; i < 3; i++) {
                assertEquals(i == shard ? 1 : 0, Wire.call("storage-" + i, 9102, request).getItemsCount());
            }
            assertEquals(1, client.cancelAllOrders(clientId));
            assertTrue(client.getOpenOrders(pair).isEmpty());
        }
    }

    static void awaitReady(UdpExchangeClient client, CurrencyPair pair) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        Exception last = null;
        while (System.nanoTime() < deadline) {
            try {
                client.getOpenOrders(pair);
                return;
            } catch (IllegalStateException failure) {
                last = failure;
                Thread.sleep(250);
            }
        }
        throw new IllegalStateException("Facade is not ready", last);
    }
}
