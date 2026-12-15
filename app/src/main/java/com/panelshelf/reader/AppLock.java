package com.panelshelf.reader;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.util.Base64;
import android.view.WindowManager;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class AppLock {
    enum Type { PIN, PASSWORD }

    private static final int ITERATIONS = 600_000;
    private static final int ATTEMPT_LIMIT = 5;
    private static final long RETRY_MS = 30_000;

    private final Activity activity;
    private final SharedPreferences prefs;
    private final ExecutorService crypto = Executors.newSingleThreadExecutor();
    private CancellationSignal biometric;
    private boolean gated;
    private boolean busy;
    private boolean closed;

    AppLock(Activity activity) {
        this.activity = activity;
        prefs = activity.getSharedPreferences("app_lock", Context.MODE_PRIVATE);
        gated = enabled();
        protectWindow();
    }

    boolean enabled() { return prefs.contains("digest"); }
    boolean locked() { return gated; }
    boolean biometricsEnabled() { return prefs.getBoolean("biometrics", false); }
    Type type() { return prefs.getBoolean("password", false) ? Type.PASSWORD : Type.PIN; }
    void background() { gated = enabled(); }
    void unlock() { gated = false; }

    void protectWindow() {
        if (enabled()) activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    boolean canUseBiometrics() {
        BiometricManager manager = activity.getSystemService(BiometricManager.class);
        return manager != null && manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                == BiometricManager.BIOMETRIC_SUCCESS;
    }

    void setBiometrics(boolean enabled) { prefs.edit().putBoolean("biometrics", enabled).apply(); }

    void disable() {
        prefs.edit().clear().apply();
        gated = false;
        protectWindow();
    }

    static String validate(Type type, String input) {
        if (type == Type.PIN && !input.matches("[0-9]{4,12}")) return "Use 4–12 digits.";
        if (type == Type.PASSWORD && (input.length() < 8 || input.length() > 128 || input.isBlank())) {
            return "Use 8–128 characters.";
        }
        return null;
    }

    void configure(Type type, String input, Consumer<String> result) {
        run(input, chars -> {
            byte[] salt = new byte[32];
            new SecureRandom().nextBytes(salt);
            byte[] digest = derive(chars, salt);
            try {
                return prefs.edit().putString("salt", encode(salt)).putString("digest", encode(digest))
                        .putBoolean("password", type == Type.PASSWORD).remove("attempts").remove("until").commit()
                        ? null : "The app lock could not be saved.";
            } finally {
                Arrays.fill(digest, (byte) 0);
            }
        }, error -> {
            if (error == null) protectWindow();
            result.accept(error);
        });
    }

    void verify(String input, Consumer<String> result) {
        long wait = prefs.getLong("until", 0) - System.currentTimeMillis();
        if (wait > 0) {
            result.accept("Try again in " + ((wait + 999) / 1000) + " seconds.");
            return;
        }
        if (input.isEmpty() || input.length() > 128) {
            result.accept(type() == Type.PIN ? "Enter your PIN." : "Enter your password.");
            return;
        }
        run(input, chars -> {
            byte[] actual = derive(chars, decode(prefs.getString("salt", "")));
            byte[] expected = decode(prefs.getString("digest", ""));
            boolean matched;
            try {
                matched = MessageDigest.isEqual(expected, actual);
            } finally {
                Arrays.fill(expected, (byte) 0);
                Arrays.fill(actual, (byte) 0);
            }
            if (matched) {
                prefs.edit().remove("attempts").remove("until").commit();
                return null;
            }
            int attempts = prefs.getInt("attempts", 0) + 1;
            if (attempts >= ATTEMPT_LIMIT) {
                prefs.edit().putInt("attempts", 0).putLong("until", System.currentTimeMillis() + RETRY_MS).commit();
                return "Too many attempts. Try again in 30 seconds.";
            }
            prefs.edit().putInt("attempts", attempts).commit();
            return type() == Type.PIN ? "Incorrect PIN." : "Incorrect password.";
        }, result);
    }

    boolean authenticateBiometric(Consumer<String> result) {
        if (biometric != null || !canUseBiometrics() || busy) return false;
        biometric = new CancellationSignal();
        try {
            new BiometricPrompt.Builder(activity)
                    .setTitle("Unlock Comic Manager")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    .setNegativeButton("Cancel", activity.getMainExecutor(), (dialog, which) -> {})
                    .build().authenticate(biometric, activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult auth) {
                            biometric = null;
                            if (!closed) result.accept(null);
                        }
                        @Override public void onAuthenticationError(int code, CharSequence error) {
                            biometric = null;
                            if (!closed) result.accept(error.toString());
                        }
                    });
            return true;
        } catch (RuntimeException unavailable) {
            biometric = null;
            return false;
        }
    }

    void close() {
        closed = true;
        if (biometric != null) biometric.cancel();
        crypto.shutdown();
    }

    private interface Operation { String execute(char[] chars) throws Exception; }

    private void run(String text, Operation operation, Consumer<String> result) {
        if (busy || closed) {
            result.accept("Please wait and try again.");
            return;
        }
        busy = true;
        char[] chars = text.toCharArray();
        crypto.execute(() -> {
            String message;
            try { message = operation.execute(chars); }
            catch (Exception failure) { message = "Unable to verify or save the app lock."; }
            finally { Arrays.fill(chars, '\0'); }
            String answer = message;
            activity.runOnUiThread(() -> {
                busy = false;
                if (!closed) result.accept(answer);
            });
        });
    }

    private static byte[] derive(char[] input, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(input, salt, ITERATIONS, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
    }

    private static String encode(byte[] data) { return Base64.encodeToString(data, Base64.NO_WRAP); }
    private static byte[] decode(String data) { return Base64.decode(data, Base64.NO_WRAP); }
}