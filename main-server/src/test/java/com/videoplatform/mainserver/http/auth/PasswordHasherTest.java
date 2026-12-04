package com.videoplatform.mainserver.http.auth;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordHasherTest {
    @Test
    void verifiesPasswordsAndRejectsMalformedHashes() {
        PasswordHasher hasher = new PasswordHasher(1000);
        char[] password = "example password".toCharArray();
        String first = hasher.hash(password);
        assertNotEquals(first, hasher.hash(password));
        assertTrue(hasher.verify(password, first));
        assertFalse(hasher.verify("wrong".toCharArray(), first));
        assertFalse(hasher.verify(password, "pbkdf2-sha256$999999999$bad$bad"));
    }
}
