package fr.polytech.polyopenstack.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.polytech.polyopenstack.api.auth.PasswordHasher;
import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    final PasswordHasher hasher = new PasswordHasher();

    @Test
    void argon2idPhcFormatRoundTrip() {
        String hash = hasher.hash("correct horse battery");
        assertTrue(hash.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"), hash);
        assertTrue(hasher.verify(hash, "correct horse battery"));
        assertFalse(hasher.verify(hash, "correct horse batterY"));
    }

    @Test
    void saltedHashesDiffer() {
        assertNotEquals(hasher.hash("same password"), hasher.hash("same password"));
    }

    @Test
    void tombstonesAndGarbageNeverMatch() {
        assertFalse(hasher.verify(PasswordHasher.UNUSABLE, "!"));
        assertFalse(hasher.verify("$argon2id$v=19$m=x$y$z", "x"));
        assertFalse(hasher.verify(null, "x"));
        assertFalse(hasher.verifyDummy("polyopenstack-dummy-password"));
    }
}
