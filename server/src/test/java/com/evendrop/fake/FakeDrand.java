package com.evendrop.fake;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpServer;

/**
 * Answers like drand's public servers, but the numbers are predictable, so it is only for tests. It needs
 * nothing but a JDK: {@code java FakeDrand.java}
 */
public class FakeDrand {

    private static final long GENESIS = 1_692_803_367;

    private final HttpServer server;
    /** While true, no round is available. */
    public volatile boolean down;

    public FakeDrand(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            long round = Long.parseLong(path.substring(path.lastIndexOf('/') + 1));
            long publishedAt = GENESIS + (round - 1) * 3;
            boolean ready = !down && publishedAt * 1000 <= System.currentTimeMillis();
            byte[] body = (ready ? answer(round) : "{\"error\":\"not yet\"}").getBytes();
            exchange.sendResponseHeaders(ready ? 200 : 425, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private static String answer(long round) {
        byte[] signature = sha256(("round " + round).getBytes());
        return "{\"round\":%d,\"randomness\":\"%s\",\"signature\":\"%s\"}"
                .formatted(round, HexFormat.of().formatHex(sha256(signature)), HexFormat.of().formatHex(signature));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void main(String[] args) throws IOException {
        new FakeDrand(12112);
        System.out.println("Fake drand is ready");
    }
}
