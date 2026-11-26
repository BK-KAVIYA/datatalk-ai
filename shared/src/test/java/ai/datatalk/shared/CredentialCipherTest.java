package ai.datatalk.shared;

import org.junit.jupiter.api.Test;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class CredentialCipherTest {
    private final CredentialCipher cipher = new CredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));

    @Test
    void encryptsWithUniqueNonceAndBindsCiphertextToConnectionAndWorkspace() {
        String encrypted = cipher.encrypt("workspace", "connection", "synthetic-secret");
        assertNotEquals(encrypted, cipher.encrypt("workspace", "connection", "synthetic-secret"));
        assertEquals("synthetic-secret", cipher.decrypt("workspace", "connection", encrypted));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("another", "connection", encrypted));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("workspace", "another", encrypted));
        byte[] modified = Base64.getDecoder().decode(encrypted);
        modified[modified.length - 1] ^= 1;
        assertThrows(IllegalStateException.class,
            () -> cipher.decrypt("workspace", "connection", Base64.getEncoder().encodeToString(modified)));
    }
}
