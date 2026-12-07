package io.ccgui.mobile.preview;

import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class EncryptedBytes {
    private static final int IV_BYTES = 12;

    private EncryptedBytes() {}

    static byte[] seal(byte[] plain, SecretKey key, byte[] purpose) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(purpose);
        byte[] iv = cipher.getIV();
        if (iv.length != IV_BYTES) throw new GeneralSecurityException("Invalid GCM nonce length");
        byte[] cipherText = cipher.doFinal(plain);
        byte[] sealed = Arrays.copyOf(iv, iv.length + cipherText.length);
        System.arraycopy(cipherText, 0, sealed, iv.length, cipherText.length);
        return sealed;
    }

    static byte[] open(byte[] sealed, SecretKey key, byte[] purpose) throws GeneralSecurityException {
        if (sealed.length <= IV_BYTES) throw new GeneralSecurityException("Incomplete encrypted data");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, sealed, 0, IV_BYTES));
        cipher.updateAAD(purpose);
        return cipher.doFinal(sealed, IV_BYTES, sealed.length - IV_BYTES);
    }
}
