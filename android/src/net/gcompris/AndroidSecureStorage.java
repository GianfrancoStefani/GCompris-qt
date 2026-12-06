/* Kids4Edu - AndroidSecureStorage.java
 *
 * SPDX-FileCopyrightText: 2026 Kids4Edu Core Platform Team
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Hardware-backed / non-exportable Android Keystore AES-256-GCM encrypted
 * secret storage for institutional session tokens (fail-closed, zero plaintext
 * on disk, zero secrets in logs, android:allowBackup="false").
 */

package net.gcompris;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public final class AndroidSecureStorage {
    private static final String TAG = "K4eSecureStorage";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LEN = 12;
    private static final int GCM_TAG_BITS = 128;

    private AndroidSecureStorage() {}

    private static String keyAlias(Context ctx) {
        String pkg = (ctx != null && ctx.getPackageName() != null && !ctx.getPackageName().isEmpty())
                ? ctx.getPackageName()
                : "eu.kids4edu.app";
        return pkg + ".secure_storage.aes256.v1";
    }

    private static String prefsName(Context ctx) {
        String pkg = (ctx != null && ctx.getPackageName() != null && !ctx.getPackageName().isEmpty())
                ? ctx.getPackageName()
                : "eu.kids4edu.app";
        return pkg.equals("eu.kids4edu.app") ? "eu.kids4edu.secure_prefs" : (pkg + ".secure_prefs");
    }

    private static SecretKey getOrCreateKey(Context ctx) throws Exception {
        String alias = keyAlias(ctx);
        KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
        ks.load(null);
        if (ks.containsAlias(alias)) {
            KeyStore.Entry entry = ks.getEntry(alias, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            // Corrupted entry type: delete and fail-closed on next read
            ks.deleteEntry(alias);
        }
        KeyGenerator keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build();
        keyGen.init(spec);
        return keyGen.generateKey();
    }

    private static String scopedKey(String service, String account) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest((service + "\u0000" + account).getBytes(StandardCharsets.UTF_8));
        return "k4e_" + Base64.encodeToString(digest, Base64.NO_WRAP | Base64.URL_SAFE);
    }

    public static boolean isAvailable(Context ctx) {
        if (ctx == null) return false;
        try {
            SecretKey key = getOrCreateKey(ctx);
            return key != null;
        } catch (Exception e) {
            Log.w(TAG, "AndroidKeyStore unavailable (fail-closed): " + e.getClass().getSimpleName());
            return false;
        }
    }

    public static boolean storeSecret(Context ctx, String service, String account, String secret) {
        if (ctx == null || service == null || service.isEmpty() || account == null || account.isEmpty()) {
            return false;
        }
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(prefsName(ctx), Context.MODE_PRIVATE);
            String prefKey = scopedKey(service, account);
            if (secret == null || secret.isEmpty()) {
                return prefs.edit().remove(prefKey).commit();
            }
            SecretKey key = getOrCreateKey(ctx);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != GCM_IV_LEN) {
                return false;
            }
            byte[] ciphertext = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ciphertext, 0, combined, iv.length, ciphertext.length);
            String encoded = Base64.encodeToString(combined, Base64.NO_WRAP);
            return prefs.edit().putString(prefKey, encoded).commit();
        } catch (Exception e) {
            // Never log secret material
            Log.e(TAG, "storeSecret failed (fail-closed): " + e.getClass().getSimpleName());
            return false;
        }
    }

    public static String getSecret(Context ctx, String service, String account) {
        if (ctx == null || service == null || service.isEmpty() || account == null || account.isEmpty()) {
            return "";
        }
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(prefsName(ctx), Context.MODE_PRIVATE);
            String prefKey = scopedKey(service, account);
            String encoded = prefs.getString(prefKey, null);
            if (encoded == null || encoded.isEmpty()) {
                return "";
            }
            byte[] combined = Base64.decode(encoded, Base64.NO_WRAP);
            if (combined.length <= GCM_IV_LEN) {
                prefs.edit().remove(prefKey).commit();
                return "";
            }
            byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_LEN);
            byte[] ciphertext = Arrays.copyOfRange(combined, GCM_IV_LEN, combined.length);
            SecretKey key = getOrCreateKey(ctx);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertext);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Fail-closed: if key invalidated or GCM tag fails, purge corrupted entry and return empty
            Log.w(TAG, "getSecret failed (fail-closed, purging entry): " + e.getClass().getSimpleName());
            try {
                String prefKey = scopedKey(service, account);
                ctx.getSharedPreferences(prefsName(ctx), Context.MODE_PRIVATE).edit().remove(prefKey).commit();
            } catch (Exception ignored) {}
            return "";
        }
    }

    public static boolean deleteSecret(Context ctx, String service, String account) {
        if (ctx == null || service == null || service.isEmpty() || account == null || account.isEmpty()) {
            return false;
        }
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(prefsName(ctx), Context.MODE_PRIVATE);
            String prefKey = scopedKey(service, account);
            return prefs.edit().remove(prefKey).commit();
        } catch (Exception e) {
            Log.e(TAG, "deleteSecret failed: " + e.getClass().getSimpleName());
            return false;
        }
    }
}
