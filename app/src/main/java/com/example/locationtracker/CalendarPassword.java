package com.example.locationtracker;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class CalendarPassword {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY = "locationtracker-calendar";
    private static final String CIPHER = "AES/GCM/NoPadding";

    private CalendarPassword() {}

    static String encrypt(String password) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        Base64.Encoder encoding = Base64.getEncoder();
        return encoding.encodeToString(cipher.getIV()) + ":"
                + encoding.encodeToString(cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)));
    }

    static String decrypt(String encrypted) throws GeneralSecurityException, IOException {
        String[] parts = encrypted.split(":", 2);
        if (parts.length != 2) throw new GeneralSecurityException("Invalid stored password");
        Base64.Decoder encoding = Base64.getDecoder();
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, encoding.decode(parts[0])));
        return new String(cipher.doFinal(encoding.decode(parts[1])), StandardCharsets.UTF_8);
    }

    private static synchronized SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY, null);
        if (existing != null) return existing;
        if (!create) throw new GeneralSecurityException("Calendar encryption key is unavailable");

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }
}
