package io.ccgui.mobile.preview;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

final class DeviceCredentialStore {
    private static final String KEY_ALIAS = "ccgui_remote_device";
    private static final String STARTUP_KEY = "startup_profile";
    private static final String STARTUP_PURPOSE = "ccgui-startup-profile-v1";
    private final SharedPreferences preferences;

    DeviceCredentialStore(Context context) {
        preferences = context.getSharedPreferences("relay_credential", Context.MODE_PRIVATE);
    }

    synchronized String load(String origin) {
        if (!origin.equals(preferences.getString("origin", ""))) return null;
        return open(preferences.getString("cookie", null), origin);
    }

    synchronized void save(String origin, String cookie) {
        String sealed = seal(cookie, origin);
        if (sealed != null) preferences.edit().putString("origin", origin).putString("cookie", sealed).apply();
    }

    synchronized StartupProfile loadStartup() {
        return StartupProfile.decode(open(preferences.getString(STARTUP_KEY, null), STARTUP_PURPOSE));
    }

    synchronized boolean saveStartup(StartupProfile profile) {
        String sealed = seal(profile.encode(), STARTUP_PURPOSE);
        if (sealed == null) return false;
        preferences.edit().putString(STARTUP_KEY, sealed).apply();
        return true;
    }

    synchronized void clearStartup() {
        preferences.edit().remove(STARTUP_KEY).apply();
    }

    private String open(String stored, String purpose) {
        if (stored == null) return null;
        try {
            byte[] bytes = EncryptedBytes.open(Base64.decode(stored, Base64.NO_WRAP), key(), purpose.getBytes(StandardCharsets.UTF_8));
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception unavailable) {
            return null;
        }
    }

    private String seal(String payload, String purpose) {
        try {
            byte[] bytes = EncryptedBytes.seal(payload.getBytes(StandardCharsets.UTF_8), key(), purpose.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Exception unavailable) {
            return null;
        }
    }

    synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) return (SecretKey) store.getKey(KEY_ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
