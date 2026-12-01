package org.example.exchange.distributed;

import org.example.exchange.wire.ExchangeWire.Packet;

import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.Executors;

public final class BusinessMain {
    private static final List<String> STORAGE_SHARDS = List.of(Wire.env("STORAGE_SHARDS", "storage-0,storage-1,storage-2").split(","));
    private static final int STORAGE_PORT = Integer.parseInt(Wire.env("STORAGE_PORT", "9102"));
    private static final int PORT = Integer.parseInt(Wire.env("BUSINESS_PORT", "9101"));
    private static volatile ElectionService election;

    private BusinessMain() { }

    public static void main(String[] args) throws Exception {
        System.out.println("Protobuf business layer on TCP " + PORT);
        try (ServerSocket server = new ServerSocket(PORT);
             ElectionService elections = new ElectionService(
                     Wire.env("ZOOKEEPER_HOST", "zookeeper:2181"),
                     Wire.env("ELECTION_ROOT", "/exchange/elections"),
                     Wire.env("BUSINESS_ID", "business-0"),
                     Integer.parseInt(Wire.env("PAIR_CAPACITY", "64")));
             var workers = Executors.newCachedThreadPool()) {
            election = elections;
            Runtime.getRuntime().addShutdownHook(new Thread(elections::close));
            while (true) {
                Socket socket = server.accept();
                workers.submit(() -> handle(socket));
            }
        }
    }

    private static void handle(Socket socket) {
        try (socket) {
            Packet request = Packet.parseDelimitedFrom(socket.getInputStream());
            if (request == null) return;
            Packet reply;
            try {
                reply = process(request);
            } catch (Exception failure) {
                reply = Wire.error(failure);
            }
            reply.writeDelimitedTo(socket.getOutputStream());
            socket.getOutputStream().flush();
        } catch (Exception e) {
            System.err.println("Business request failed: " + e.getMessage());
        }
    }

    static Packet process(Packet p) throws Exception {
        switch (p.getOp()) {
            case "PLACE_ORDER" -> {
                validateOrder(p);
                requireOwner(p);
                return placeOrder(p);
            }
            case "OPEN_ORDERS" -> {
                requireField(p.getBase(), "base");
                requireField(p.getQuote(), "quote");
                if (p.getBase().equals(p.getQuote())) throw new IllegalArgumentException("Currencies must differ");
                requireOwner(p);
                return Wire.call(storageHost(storageIndex(p)), STORAGE_PORT, p);
            }
            case "TRADES" -> {
                return Wire.call(storageHost(p.getStorageShard()), STORAGE_PORT, p);
            }
            case "TAKE_NOTIFICATIONS", "CANCEL_ALL" -> {
                requireField(p.getClientId(), "clientId");
                return inTransaction(p, storageHost(p.getStorageShard()));
            }
            default -> throw new IllegalArgumentException("Unknown business operation: " + p.getOp());
        }
    }

    private static Packet inTransaction(Packet request, String host) throws Exception {
        try (Socket storage = Wire.connect(host, STORAGE_PORT)) {
            Wire.exchange(storage, Wire.packet("BEGIN").build());
            try {
                Packet response = Wire.exchange(storage, request);
                Wire.exchange(storage, Wire.packet("COMMIT").build());
                return response;
            } catch (Exception failure) {
                rollback(storage, failure);
                throw failure;
            }
        }
    }

    static int storageIndex(Packet p) {
        return ShardRouting.index(p.getBase(), p.getQuote(), STORAGE_SHARDS.size());
    }

    private static String storageHost(long index) {
        if (index < 0 || index >= STORAGE_SHARDS.size()) {
            throw new IllegalArgumentException("Invalid storage shard " + index);
        }
        return STORAGE_SHARDS.get((int) index).trim();
    }

    static void requireOwner(Packet p) throws Exception {
        if (election == null || !election.owns(p.getBase(), p.getQuote())) {
            throw new IllegalStateException("This server is not elected for " + p.getBase() + "/" + p.getQuote());
        }
    }

    private static Packet placeOrder(Packet p) throws Exception {
        String clientId = p.getClientId();
        String side = p.getSide();
        BigDecimal quantity = new BigDecimal(p.getQuantity());
        BigDecimal limitPrice = new BigDecimal(p.getPrice());
        BigDecimal remaining = quantity;

        try (Socket storage = Wire.connect(storageHost(storageIndex(p)), STORAGE_PORT)) {
            Wire.exchange(storage, Wire.packet("BEGIN").build());
            try {
                long orderId = Wire.exchange(storage, Wire.packet("INSERT_ORDER")
                        .setClientId(clientId).setBase(p.getBase()).setQuote(p.getQuote())
                        .setSide(side).setQuantity(p.getQuantity()).setPrice(p.getPrice()).build()).getOrderId();
                while (remaining.signum() > 0) {
                    Packet matched = Wire.exchange(storage, Wire.packet("FIND_MATCH")
                            .setBase(p.getBase()).setQuote(p.getQuote()).setSide(side)
                            .setPrice(p.getPrice()).build());
                    if (!matched.getFound()) break;

                    BigDecimal matchedRemaining = new BigDecimal(matched.getRemaining());
                    BigDecimal traded = remaining.min(matchedRemaining);
                    remaining = remaining.subtract(traded);
                    BigDecimal otherRemaining = matchedRemaining.subtract(traded);
                    Wire.exchange(storage, Wire.packet("UPDATE_REMAINING")
                            .setOrderId(orderId).setRemaining(remaining.toPlainString()).build());
                    Wire.exchange(storage, Wire.packet("UPDATE_REMAINING")
                            .setOrderId(matched.getOrderId()).setRemaining(otherRemaining.toPlainString()).build());

                    boolean buy = side.equals("BUY");
                    String buyer = buy ? clientId : matched.getClientId();
                    String seller = buy ? matched.getClientId() : clientId;
                    long buyId = buy ? orderId : matched.getOrderId();
                    long sellId = buy ? matched.getOrderId() : orderId;
                    long tradeId = Wire.exchange(storage, Wire.packet("INSERT_TRADE")
                            .setBase(p.getBase()).setQuote(p.getQuote())
                            .setPrice(matched.getPrice()).setQuantity(traded.toPlainString())
                            .setBuyOrderId(buyId).setSellOrderId(sellId)
                            .setBuyerId(buyer).setSellerId(seller).build()).getTradeId();
                    Wire.exchange(storage, Wire.packet("SAVE_NOTIFICATION")
                            .setClientId(buyer).setTradeId(tradeId).build());
                    Wire.exchange(storage, Wire.packet("SAVE_NOTIFICATION")
                            .setClientId(seller).setTradeId(tradeId).build());
                }
                Wire.exchange(storage, Wire.packet("COMMIT").build());
                return Wire.packet("ORDER")
                        .setOrderId(orderId).setClientId(clientId)
                        .setBase(p.getBase()).setQuote(p.getQuote()).setSide(side)
                        .setPrice(limitPrice.toPlainString()).setQuantity(quantity.toPlainString())
                        .setRemaining(remaining.toPlainString()).build();
            } catch (Exception failure) {
                rollback(storage, failure);
                throw failure;
            }
        }
    }

    private static void rollback(Socket socket, Exception failure) {
        try { Wire.exchange(socket, Wire.packet("ROLLBACK").build()); }
        catch (Exception ignored) { failure.addSuppressed(ignored); }
    }

    static void validateOrder(Packet p) {
        requireField(p.getClientId(), "clientId");
        requireField(p.getBase(), "base");
        requireField(p.getQuote(), "quote");
        if (p.getBase().equals(p.getQuote())) throw new IllegalArgumentException("Currencies must differ");
        if (!p.getSide().equals("BUY") && !p.getSide().equals("SELL"))
            throw new IllegalArgumentException("Side must be BUY or SELL");
        if (new BigDecimal(p.getQuantity()).signum() <= 0 || new BigDecimal(p.getPrice()).signum() <= 0)
            throw new IllegalArgumentException("Quantity and price must be positive");
    }

    private static void requireField(String value, String field) {
        if (value.isBlank() || value.contains("|") || value.contains("\n") || value.contains("\r"))
            throw new IllegalArgumentException("Invalid " + field);
    }
}
