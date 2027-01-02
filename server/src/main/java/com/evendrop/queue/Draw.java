package com.evendrop.queue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The random order of everyone who joined early. The same inputs always give the same order. */
public final class Draw {

    private record Ticket(UUID entry, byte[] number) {
    }

    private Draw() {
    }

    /**
     * @param seed       chosen by us before the drop, with its fingerprint published
     * @param randomness the public random number from drand, as hex, unknown to anyone until entries close
     */
    public static List<UUID> order(byte[] seed, String randomness, List<UUID> entries) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            sha256.update(seed);
            byte[] key = sha256.digest(HexFormat.of().parseHex(randomness));
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            return entries.stream()
                    .map(entry -> new Ticket(entry, hmac.doFinal(entry.toString().getBytes(StandardCharsets.US_ASCII))))
                    .sorted(Comparator.comparing(Ticket::number, java.util.Arrays::compareUnsigned))
                    .map(Ticket::entry)
                    .toList();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String fingerprint(byte[] seed) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(seed));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
