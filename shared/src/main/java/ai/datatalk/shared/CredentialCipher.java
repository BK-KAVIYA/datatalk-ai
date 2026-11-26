package ai.datatalk.shared;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

public final class CredentialCipher {
    private static final int NONCE_BYTES = 12;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public CredentialCipher(String base64Key) {
        byte[] bytes = Base64.getDecoder().decode(base64Key);
        if (bytes.length != 32) {
            throw new IllegalArgumentException("CREDENTIAL_ENCRYPTION_KEY must encode 32 bytes");
        }
        key = new SecretKeySpec(bytes, "AES");
    }

    public String encrypt(String workspaceId, String connectionId, String secret) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, nonce, workspaceId, connectionId)
                .doFinal(secret.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length)
                .put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not encrypt the database credential", exception);
        }
    }

    public String decrypt(String workspaceId, String connectionId, String encoded) {
        try {
            ByteBuffer input = ByteBuffer.wrap(Base64.getDecoder().decode(encoded));
            if (input.remaining() < NONCE_BYTES + 16) {
                throw new IllegalArgumentException("Invalid credential length");
            }
            byte[] nonce = new byte[NONCE_BYTES];
            input.get(nonce);
            byte[] encrypted = new byte[input.remaining()];
            input.get(encrypted);
            return new String(cipher(Cipher.DECRYPT_MODE, nonce, workspaceId, connectionId)
                .doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IllegalStateException("Could not decrypt the database credential");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String workspaceId, String connectionId)
        throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD((workspaceId + ":" + connectionId).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
