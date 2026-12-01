package org.example.exchange.tests.lab8;

import org.example.exchange.distributed.ElectionRegistry;
import org.example.exchange.model.CurrencyPair;
import org.example.exchange.model.OrderSide;
import org.example.exchange.udp.UdpExchangeClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "ELECTION_PHASE", matches = "seed|verify")
class DockerElectionFailoverTest {
    private static final CurrencyPair PAIR = new CurrencyPair("FAILOVER", "USD");
    private static final String BUYER = "failover-buyer";
    private static final String SELLER = "failover-seller";

    @Test
    void replacementWorkerCanTradeAgainstThePreviouslySavedOrder() throws Exception {
        try (ElectionRegistry registry = new ElectionRegistry(System.getenv("ZOOKEEPER_HOST"), "/exchange/elections");
             UdpExchangeClient client = new UdpExchangeClient(
                     new InetSocketAddress(System.getenv("EXCHANGE_HOST"), 9000), Duration.ofSeconds(5))) {
            DockerElectionIntegrationTest.awaitReady(client, PAIR);
            var leader = registry.leader(ElectionRegistry.key(PAIR.base(), PAIR.quote()));
            assertNotNull(leader);
            if ("seed".equals(System.getenv("ELECTION_PHASE"))) {
                assertEquals("business-0", leader.worker());
                assertTrue(client.getOpenOrders(PAIR).isEmpty());
                client.placeOrder(BUYER, PAIR, OrderSide.BUY, new BigDecimal("7"), new BigDecimal("2"));
                assertEquals(1, client.getOpenOrders(PAIR).size());
            } else {
                assertNotEquals("business-0", leader.worker());
                var orders = client.getOpenOrders(PAIR);
                assertEquals(1, orders.size());
                var original = orders.getFirst();
                assertEquals(BUYER, original.clientId());
                assertEquals(0, new BigDecimal("7").compareTo(original.remainingQuantity()));
                var sell = client.placeOrder(SELLER, PAIR, OrderSide.SELL, new BigDecimal("7"), new BigDecimal("2"));
                assertTrue(sell.isFilled());
                assertTrue(client.getOpenOrders(PAIR).isEmpty());
                assertTrue(client.getTrades().stream().anyMatch(t ->
                        t.buyOrderId() == original.id() && t.sellOrderId() == sell.id() && t.pair().equals(PAIR)));
            }
        }
    }
}
