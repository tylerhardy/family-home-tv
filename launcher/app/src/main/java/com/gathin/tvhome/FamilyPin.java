package com.gathin.tvhome;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Base64;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * family: PIN hashing and the wrong-attempt lockout. Pure Java so it is unit-tested on the JVM.
 *
 * The PIN is kept only as "iterations:salt:hash" (PBKDF2-HMAC-SHA256, 16-byte salt). A 4-digit PIN has 10,000
 * values, so the hash slows an offline guess on a copied prefs file but cannot stop one; the real protection is
 * the lockout and the app's private storage.
 */
final class FamilyPin {
    static final int MAX_ATTEMPTS = 5;
    /** The first lockout; each wrong PIN after one doubles it, up to MAX_LOCKOUT_MS, until a right PIN. */
    static final long LOCKOUT_MS = 60_000L, MAX_LOCKOUT_MS = 5 * 60_000L;
    static final int MIN_LENGTH = 4, MAX_LENGTH = 8;
    private static final int ITERATIONS = 20_000;

    private FamilyPin() { }

    static boolean validFormat(String pin) {
        if (pin == null || pin.length() < MIN_LENGTH || pin.length() > MAX_LENGTH) return false;
        for (int i = 0; i < pin.length(); i++) if (pin.charAt(i) < '0' || pin.charAt(i) > '9') return false;
        return true;
    }

    /** A stored hash as hash() writes it, the shape the companion app sends for a new PIN (server.py pin_hash):
     *  iterations of at least ITERATIONS, a 16-byte salt and a 32-byte key. */
    static boolean validHash(String stored) {
        if (stored == null) return false;
        String[] parts = stored.split(":");
        if (parts.length != 3) return false;
        try {
            int iterations = Integer.parseInt(parts[0]);
            return iterations >= ITERATIONS && iterations <= 1_000_000
                    && Base64.getDecoder().decode(parts[1]).length == 16
                    && Base64.getDecoder().decode(parts[2]).length == 32;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String hash(String pin) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return ITERATIONS + ":" + b64(salt) + ":" + b64(derive(pin, salt, ITERATIONS));
    }

    static boolean verify(String pin, String stored) {
        if (pin == null || stored == null) return false;
        String[] parts = stored.split(":");
        if (parts.length != 3) return false;
        try {
            int iterations = Integer.parseInt(parts[0]);
            byte[] salt = Base64.getDecoder().decode(parts[1]);
            byte[] expected = Base64.getDecoder().decode(parts[2]);
            return MessageDigest.isEqual(expected, derive(pin, salt, iterations));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Milliseconds left in a first lockout that started at lockedAt, or 0 when there is none. */
    static long lockoutLeft(long lockedAt, long now) {
        return lockoutLeft(lockedAt, LOCKOUT_MS, now);
    }

    /** Milliseconds left in a lockout of the given length that started at lockedAt, or 0. A clock set back
     *  (now before lockedAt) can't stretch it past its length. */
    static long lockoutLeft(long lockedAt, long length, long now) {
        if (lockedAt <= 0) return 0;
        long left = lockedAt + length - now;
        return left > 0 && left <= length ? left : 0;
    }

    /** The length of the nth lockout since the last right PIN (n from 1): 1, 2, 4 minutes, then 5. */
    static long lockoutMs(int n) {
        if (n <= 0) return 0;
        return Math.min(LOCKOUT_MS << Math.min(n - 1, 8), MAX_LOCKOUT_MS);
    }

    private static byte[] derive(String pin, byte[] salt, int iterations) {
        try {
            KeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, iterations, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 unavailable", e);
        }
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }
}
