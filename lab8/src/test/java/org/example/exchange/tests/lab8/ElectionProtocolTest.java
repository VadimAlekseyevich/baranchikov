package org.example.exchange.tests.lab8;

import org.example.exchange.distributed.ElectionRegistry;
import org.example.exchange.distributed.Wire;
import org.example.exchange.wire.ExchangeWire.Packet;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ElectionProtocolTest {
    @Test
    void pairKeysAreNormalizedAndSafeForZooKeeperPaths() {
        assertEquals(ElectionRegistry.key("EUR", "USD"), ElectionRegistry.key(" eur ", "usd"));
        assertNotEquals(ElectionRegistry.key("EUR", "USD"), ElectionRegistry.key("USD", "EUR"));
        assertNotEquals(ElectionRegistry.key("A:B", "C"), ElectionRegistry.key("A", "B:C"));
        assertFalse(ElectionRegistry.key("A/B", "C").contains("/"));
    }

    @Test
    void electionOrderUsesSequenceNotProtectionPrefix() {
        assertTrue(ElectionRegistry.sequence("_c_zzz-candidate-0000000002")
                < ElectionRegistry.sequence("_c_aaa-candidate-0000000010"));
    }

    @Test
    void globalRequestsCarryTheStorageShard() throws Exception {
        Packet request = Wire.packet("CANCEL_ALL").setClientId("client").setStorageShard(2).build();
        var output = new ByteArrayOutputStream();
        request.writeDelimitedTo(output);
        Packet restored = Packet.parseDelimitedFrom(new ByteArrayInputStream(output.toByteArray()));
        assertEquals(2, restored.getStorageShard());
        assertEquals("client", restored.getClientId());
    }
}
