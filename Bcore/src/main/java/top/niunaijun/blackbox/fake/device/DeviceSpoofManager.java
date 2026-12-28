package top.niunaijun.blackbox.fake.device;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.utils.Md5Utils;
import top.niunaijun.blackbox.utils.Slog;

public final class DeviceSpoofManager {
    private static final String TAG = "DeviceSpoofManager";
    private static final String PREFS_NAME = "DeviceSpoofProfiles";

    private static final String KEY_MANUFACTURER = "manufacturer_";
    private static final String KEY_MODEL = "model_";
    private static final String KEY_BRAND = "brand_";
    private static final String KEY_DEVICE = "device_";
    private static final String KEY_PRODUCT = "product_";
    private static final String KEY_FINGERPRINT = "fingerprint_";
    private static final String KEY_SERIAL = "serial_";
    private static final String KEY_ANDROID_ID = "android_id_";
    private static final String GENERATED_ANDROID_IDS_DIR = "device-spoof-android-ids";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private DeviceSpoofManager() {
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static DeviceSpoofProfile getProfile(int userId) {
        DeviceSpoofProfile defaults = getDefaultProfile(userId);
        SharedPreferences prefs = prefs();
        return new DeviceSpoofProfile(
                valueOrDefault(prefs.getString(KEY_MANUFACTURER + userId, null), defaults.manufacturer),
                valueOrDefault(prefs.getString(KEY_BRAND + userId, null), defaults.brand),
                valueOrDefault(prefs.getString(KEY_MODEL + userId, null), defaults.model),
                valueOrDefault(prefs.getString(KEY_DEVICE + userId, null), defaults.device),
                valueOrDefault(prefs.getString(KEY_PRODUCT + userId, null), defaults.product),
                valueOrDefault(prefs.getString(KEY_FINGERPRINT + userId, null), defaults.fingerprint),
                valueOrDefault(prefs.getString(KEY_SERIAL + userId, null), defaults.serial),
                valueOrDefault(prefs.getString(KEY_ANDROID_ID + userId, null), defaults.androidId)
        );
    }

    public static DeviceSpoofProfile getDefaultProfile(int userId) {
        return new DeviceSpoofProfile(
                "Google",
                "google",
                "Pixel 6",
                "oriole",
                "oriole",
                "google/oriole/oriole:12/SP1A.210812.015/7679548:user/release-keys",
                "1A2B3C4D5E6F",
                getOrCreateGeneratedAndroidId(userId)
        );
    }

    public static DeviceSpoofProfile getSamsungPreset(int userId) {
        return new DeviceSpoofProfile(
                "Samsung",
                "samsung",
                "Galaxy S26+",
                "s26plus",
                "s26plus",
                "samsung/s26plus/s26plus:16/BBX1.260329.001/S26PLUS:user/release-keys",
                "S26PBBX260329",
                getOrCreateGeneratedAndroidId(userId)
        );
    }

    public static void saveUserProfile(int userId, String manufacturer, String model, String androidId) {
        DeviceSpoofProfile profile = buildCustomProfile(userId, manufacturer, model, androidId);
        prefs().edit()
                .putString(KEY_MANUFACTURER + userId, profile.manufacturer)
                .putString(KEY_BRAND + userId, profile.brand)
                .putString(KEY_MODEL + userId, profile.model)
                .putString(KEY_DEVICE + userId, profile.device)
                .putString(KEY_PRODUCT + userId, profile.product)
                .putString(KEY_FINGERPRINT + userId, profile.fingerprint)
                .putString(KEY_SERIAL + userId, profile.serial)
                .putString(KEY_ANDROID_ID + userId, profile.androidId)
                .commit();
    }

    public static void resetToDefaults(int userId) {
        prefs().edit()
                .remove(KEY_MANUFACTURER + userId)
                .remove(KEY_BRAND + userId)
                .remove(KEY_MODEL + userId)
                .remove(KEY_DEVICE + userId)
                .remove(KEY_PRODUCT + userId)
                .remove(KEY_FINGERPRINT + userId)
                .remove(KEY_SERIAL + userId)
                .remove(KEY_ANDROID_ID + userId)
                .commit();
    }

    public static void applyToCurrentProcess(int userId) {
        try {
            DeviceSpoofProfile profile = getProfile(userId);
            String pkgName = null;
            try {
                pkgName = BActivityThread.getAppPackageName();
            } catch (Throwable ignored) {
            }
            if (!TextUtils.isEmpty(pkgName)) {
                String pkgId = getPackageAndroidId(userId, pkgName);
                if (isValidAndroidId(pkgId)) {
                    String pkgSerial = stableSerial(profile.manufacturer + "_" + profile.model + "_" + pkgId);
                    String pkgFingerprint = profile.brand + "/" + profile.product + "/" + profile.device + ":16/BBX1." + pkgId.substring(0, 6).toUpperCase(Locale.US) + "/" + pkgId.substring(6, 12).toUpperCase(Locale.US) + ":user/release-keys";
                    profile = new DeviceSpoofProfile(
                            profile.manufacturer,
                            profile.brand,
                            profile.model,
                            profile.device,
                            profile.product,
                            pkgFingerprint,
                            pkgSerial,
                            pkgId
                    );
                }
            }
            DeviceBuildSpoofer.apply(profile);
            NativeCore.setDeviceSpoof(
                    profile.manufacturer,
                    profile.brand,
                    profile.model,
                    profile.device,
                    profile.product,
                    profile.fingerprint,
                    profile.serial
            );
            Slog.d(TAG, "Applied device spoof for user " + userId + ": " + profile.manufacturer + " " + profile.model);
        } catch (Throwable e) {
            Slog.w(TAG, "Failed to apply device spoof for user " + userId + ": " + e.getMessage());
        }
    }

    public static String getAndroidIdForCurrentUser() {
        int userId;
        String packageName = null;
        try {
            userId = BActivityThread.getUserId();
            packageName = BActivityThread.getAppPackageName();
        } catch (Throwable e) {
            userId = 0;
        }
        if (!TextUtils.isEmpty(packageName)) {
            String pkgId = getPackageAndroidId(userId, packageName);
            if (isValidAndroidId(pkgId)) {
                return pkgId;
            }
        }
        return getProfile(userId).androidId;
    }

    public static synchronized String getPackageAndroidId(int userId, String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return null;
        }
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        String safePkg = slugify(packageName);
        File idFile = new File(directory, "pkg-" + userId + "-" + safePkg + ".id");
        try {
            String storedId = readGeneratedAndroidId(idFile);
            return isValidAndroidId(storedId) ? storedId : null;
        } catch (IOException e) {
            return null;
        }
    }

    public static String getMacAddressForCurrentUser() {
        int userId = 0;
        String packageName = null;
        try {
            userId = BActivityThread.getUserId();
            packageName = BActivityThread.getAppPackageName();
        } catch (Throwable ignored) {
        }
        if (!TextUtils.isEmpty(packageName)) {
            String pkgMac = getPackageMacAddress(userId, packageName);
            if (!TextUtils.isEmpty(pkgMac)) {
                return pkgMac;
            }
        }
        return "02:1a:2b:3c:4d:5e";
    }

    public static synchronized String getPackageMacAddress(int userId, String packageName) {
        if (TextUtils.isEmpty(packageName)) return null;
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        String safePkg = slugify(packageName);
        File macFile = new File(directory, "pkg-" + userId + "-" + safePkg + ".mac");
        try {
            if (!macFile.isFile() || macFile.length() != 17) return null;
            byte[] bytes = new byte[17];
            try (RandomAccessFile input = new RandomAccessFile(macFile, "r")) {
                input.readFully(bytes);
                return new String(bytes, StandardCharsets.US_ASCII).toLowerCase(Locale.US);
            }
        } catch (IOException e) {
            return null;
        }
    }

    public static synchronized String resetPackageMacAddress(int userId, String packageName) {
        byte[] b = new byte[6];
        SECURE_RANDOM.nextBytes(b);
        b[0] = (byte) ((b[0] & 0xfe) | 0x02);
        String mac = String.format(Locale.US, "%02x:%02x:%02x:%02x:%02x:%02x",
                b[0] & 0xff, b[1] & 0xff, b[2] & 0xff, b[3] & 0xff, b[4] & 0xff, b[5] & 0xff);
        if (TextUtils.isEmpty(packageName)) return mac;
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) return mac;
        String safePkg = slugify(packageName);
        File macFile = new File(directory, "pkg-" + userId + "-" + safePkg + ".mac");
        try {
            AtomicFile atomicFile = new AtomicFile(macFile);
            FileOutputStream output = atomicFile.startWrite();
            try {
                output.write(mac.getBytes(StandardCharsets.US_ASCII));
                atomicFile.finishWrite(output);
            } catch (IOException e) {
                atomicFile.failWrite(output);
                throw e;
            }
        } catch (IOException e) {
            Slog.w(TAG, "Could not persist package MAC for " + packageName, e);
        }
        return mac;
    }

    public static synchronized String resetPackageAndroidId(int userId, String packageName) {
        String generatedId = generateRandomAndroidId();
        resetPackageMacAddress(userId, packageName);
        if (TextUtils.isEmpty(packageName)) {
            return generatedId;
        }
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            return generatedId;
        }
        String safePkg = slugify(packageName);
        File idFile = new File(directory, "pkg-" + userId + "-" + safePkg + ".id");
        File lockFile = new File(directory, "pkg-" + userId + "-" + safePkg + ".lock");
        try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = lockAccess.getChannel();
             FileLock ignored = channel.lock()) {
            AtomicFile atomicFile = new AtomicFile(idFile);
            FileOutputStream output = atomicFile.startWrite();
            try {
                output.write(generatedId.getBytes(StandardCharsets.US_ASCII));
                atomicFile.finishWrite(output);
            } catch (IOException e) {
                atomicFile.failWrite(output);
                throw e;
            }
            return generatedId;
        } catch (IOException e) {
            Slog.w(TAG, "Could not persist package Android ID for " + packageName, e);
            return generatedId;
        }
    }

    public static boolean isValidAndroidId(String value) {
        return !TextUtils.isEmpty(value) && value.matches("(?i)[0-9a-f]{16}");
    }

    private static DeviceSpoofProfile buildCustomProfile(int userId, String manufacturer, String model, String androidId) {
        String safeManufacturer = normalizeManufacturer(manufacturer);
        String safeBrand = normalizeBrand(safeManufacturer);
        String safeModel = normalizeModel(model);
        String safeDevice = slugify(safeModel);
        String safeProduct = safeDevice;
        String safeFingerprint = safeBrand + "/" + safeProduct + "/" + safeDevice + ":16/BBX1.260329.001/BBB001:user/release-keys";
        String safeSerial = stableSerial(safeManufacturer + "_" + safeModel + "_" + userId);
        String safeAndroidId = normalizeAndroidId(androidId, userId);
        return new DeviceSpoofProfile(
                safeManufacturer,
                safeBrand,
                safeModel,
                safeDevice,
                safeProduct,
                safeFingerprint,
                safeSerial,
                safeAndroidId
        );
    }

    private static String normalizeManufacturer(String manufacturer) {
        if (TextUtils.isEmpty(manufacturer)) {
            return "Google";
        }
        String trimmed = manufacturer.trim();
        if (trimmed.length() == 1) {
            return trimmed.toUpperCase(Locale.US);
        }
        return trimmed.substring(0, 1).toUpperCase(Locale.US) + trimmed.substring(1);
    }

    private static String normalizeBrand(String manufacturer) {
        return slugify(manufacturer);
    }

    private static String normalizeModel(String model) {
        if (TextUtils.isEmpty(model)) {
            return "Pixel 6";
        }
        return model.trim();
    }

    private static String normalizeAndroidId(String androidId, int userId) {
        if (!TextUtils.isEmpty(androidId)) {
            String normalized = androidId.trim().toLowerCase(Locale.US);
            if (isValidAndroidId(normalized)) {
                return normalized;
            }
        }
        return getOrCreateGeneratedAndroidId(userId);
    }

    private static synchronized String getOrCreateGeneratedAndroidId(int userId) {
        File directory = new File(BlackBoxCore.getContext().getFilesDir(), GENERATED_ANDROID_IDS_DIR);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            Slog.w(TAG, "Could not create Android ID storage directory; using stable fallback");
            return stableFallbackAndroidId(userId);
        }

        File idFile = new File(directory, "user-" + userId + ".id");
        File lockFile = new File(directory, "user-" + userId + ".lock");
        try (RandomAccessFile lockAccess = new RandomAccessFile(lockFile, "rw");
             FileChannel channel = lockAccess.getChannel();
             FileLock ignored = channel.lock()) {
            String storedId = readGeneratedAndroidId(idFile);
            if (isValidAndroidId(storedId)) {
                return storedId;
            }

            String generatedId = generateRandomAndroidId();
            AtomicFile atomicFile = new AtomicFile(idFile);
            FileOutputStream output = atomicFile.startWrite();
            try {
                output.write(generatedId.getBytes(StandardCharsets.US_ASCII));
                atomicFile.finishWrite(output);
            } catch (IOException e) {
                atomicFile.failWrite(output);
                throw e;
            }
            return generatedId;
        } catch (IOException e) {
            Slog.w(TAG, "Could not persist generated Android ID; using stable fallback", e);
            return stableFallbackAndroidId(userId);
        }
    }

    private static String readGeneratedAndroidId(File idFile) throws IOException {
        if (!idFile.isFile() || idFile.length() != 16) {
            return null;
        }
        byte[] bytes = new byte[16];
        try (RandomAccessFile input = new RandomAccessFile(idFile, "r")) {
            input.readFully(bytes);
            return new String(bytes, StandardCharsets.US_ASCII).toLowerCase(Locale.US);
        }
    }

    private static String generateRandomAndroidId() {
        byte[] bytes = new byte[8];
        SECURE_RANDOM.nextBytes(bytes);
        char[] hex = new char[bytes.length * 2];
        final char[] alphabet = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            hex[i * 2] = alphabet[value >>> 4];
            hex[i * 2 + 1] = alphabet[value & 0x0f];
        }
        return new String(hex);
    }

    private static String stableFallbackAndroidId(int userId) {
        String hash = Md5Utils.md5("blackbox_android_id_fallback_" + BlackBoxCore.getHostPkg() + "_" + userId);
        return TextUtils.isEmpty(hash) ? "0f0f0f0f0f0f0f0f" : hash.substring(0, 16).toLowerCase(Locale.US);
    }

    private static String stableSerial(String seed) {
        String hash = Md5Utils.md5(seed);
        if (TextUtils.isEmpty(hash)) {
            return "BBB000000000";
        }
        String normalized = hash.toUpperCase(Locale.US);
        return normalized.length() >= 12 ? normalized.substring(0, 12) : String.format(Locale.US, "%1$-12s", normalized).replace(' ', '0');
    }

    private static String valueOrDefault(String value, String fallback) {
        return TextUtils.isEmpty(value) ? fallback : value;
    }

    private static String slugify(String input) {
        if (TextUtils.isEmpty(input)) {
            return "device";
        }
        String normalized = input.toLowerCase(Locale.US).replaceAll("[^a-z0-9]+", "");
        return TextUtils.isEmpty(normalized) ? "device" : normalized;
    }
}
