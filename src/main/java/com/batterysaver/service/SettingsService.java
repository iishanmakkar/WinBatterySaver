package com.batterysaver.service;

import com.batterysaver.constants.AppConstants;
import com.batterysaver.util.PortableMode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.prefs.Preferences;

/**
 * Settings persistence.
 * - Portable mode: JSON file next to exe (portable.flag or --portable), via PortableMode.
 * - Installed mode: JSON in %APPDATA%\BatterySaver\config.json, fallback to Preferences for migration.
 * New fields: chargeLimitPercent (60-100, default 80), hotkeyModifiers/Vk, updateCheckEnabled + repoSlug.
 */
public class SettingsService {
    private static final String NODE = "BatterySaver";

    public static class Config {
        public int lowBatteryThreshold = 20;   // used by the low-battery toast
        public int criticalBatteryThreshold = 10;
        public int dimPercent = 40;
        public boolean autoStart = true;
        // Auto Power Saver at low battery: when discharging at or below this %,
        // Power Saver is enabled automatically (0 disables). Maximum-runtime safety net.
        public int autoSaverAtPercent = 20;
        // Phase 7-9 new fields
        public int chargeLimitPercent = 80; // 60-100
        public boolean chargeLimitEnabled = true;
        public int hotkeyModifiers = 0x0003; // MOD_CONTROL|MOD_ALT
        public int hotkeyVk = 0x42; // 'B'
        public boolean idleDimmingEnabled = true;
        public int idleMinutes = 2;
        public boolean updateCheckEnabled = false; // 0-cost: disabled by default
        public String updateRepoSlug = AppConstants.GITHUB_REPO; // default from About/GitHub constant
        public String theme = "Dark"; // "Dark" or "Light"
        public boolean ecoQosEnabled = true; // EnergyStar EcoQoS throttling
        public String ecoQosWhitelistStr = "logioptionsplus.exe, steam.exe, discord.exe, obs64.exe";

        /** Field-by-field copy - UI edits a copy so the live config is only ever
         *  replaced atomically via SettingsService.save() + vm.updateConfig(). */
        public Config copy() {
            Config c = new Config();
            c.lowBatteryThreshold = lowBatteryThreshold;
            c.criticalBatteryThreshold = criticalBatteryThreshold;
            c.dimPercent = dimPercent;
            c.autoStart = autoStart;
            c.autoSaverAtPercent = autoSaverAtPercent;
            c.chargeLimitPercent = chargeLimitPercent;
            c.chargeLimitEnabled = chargeLimitEnabled;
            c.hotkeyModifiers = hotkeyModifiers;
            c.hotkeyVk = hotkeyVk;
            c.idleDimmingEnabled = idleDimmingEnabled;
            c.idleMinutes = idleMinutes;
            c.updateCheckEnabled = updateCheckEnabled;
            c.updateRepoSlug = updateRepoSlug;
            c.theme = theme;
            c.ecoQosEnabled = ecoQosEnabled;
            c.ecoQosWhitelistStr = ecoQosWhitelistStr;
            return c;
        }
    }

    private static Preferences prefs = Preferences.userNodeForPackage(SettingsService.class).node(NODE);

    public static Config load() {
        boolean portable = PortableMode.isPortable();
        return loadFrom(PortableMode.getConfigPath(), portable ? null : prefs);
    }

    /** Path/prefs-injected for tests: JSON first, Preferences fallback (migration). */
    static Config loadFrom(Path jsonPath, Preferences prefs) {
        Config cfg = loadFromJson(jsonPath);
        if (cfg != null) return cfg;
        if (prefs == null) return new Config(); // portable mode: no Preferences fallback/mirror

        Config c = new Config();
        c.lowBatteryThreshold = prefs.getInt("lowBatteryThreshold", 20);
        c.criticalBatteryThreshold = prefs.getInt("criticalBatteryThreshold", 10);
        c.dimPercent = prefs.getInt("dimPercent", 40);
        c.autoStart = prefs.getBoolean("autoStart", true);
        c.autoSaverAtPercent = prefs.getInt("autoSaverAtPercent", 20);
        c.chargeLimitPercent = prefs.getInt("chargeLimitPercent", 80);
        c.chargeLimitEnabled = prefs.getBoolean("chargeLimitEnabled", true);
        c.hotkeyModifiers = prefs.getInt("hotkeyModifiers", 0x0003);
        c.hotkeyVk = prefs.getInt("hotkeyVk", 0x42);
        c.idleDimmingEnabled = prefs.getBoolean("idleDimmingEnabled", true);
        c.idleMinutes = prefs.getInt("idleMinutes", 2);
        c.updateCheckEnabled = prefs.getBoolean("updateCheckEnabled", false);
        c.updateRepoSlug = prefs.get("updateRepoSlug", AppConstants.GITHUB_REPO);
        c.theme = prefs.get("theme", "Dark");
        c.ecoQosEnabled = prefs.getBoolean("ecoQosEnabled", true);
        c.ecoQosWhitelistStr = prefs.get("ecoQosWhitelistStr", "logioptionsplus.exe, steam.exe, discord.exe, obs64.exe");
        clamp(c);
        return c;
    }

    /** Synchronized: the tray menu (AWT EDT) and Settings save (FX) can both call this.
     *  @return true only when the JSON write succeeded (callers must not swap live
     *          config or claim success on false). */
    public static synchronized boolean save(Config cfg) {
        return saveTo(cfg, PortableMode.getConfigPath(), PortableMode.isPortable() ? null : prefs);
    }

    /** Path/prefs-injected for tests; returns true when the JSON write succeeded. */
    static synchronized boolean saveTo(Config cfg, Path jsonPath, Preferences prefs) {
        clamp(cfg);
        boolean jsonOk = true;
        Path tmp = null;
        try {
            Files.createDirectories(jsonPath.getParent());
            String json = toJson(cfg);
            // Unique temp name: a fixed ".tmp" let two concurrent saves truncate
            // each other and move a half-written/older snapshot into place.
            tmp = Files.createTempFile(jsonPath.getParent(), "config-", ".tmp");
            Files.writeString(tmp, json, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(tmp, jsonPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, jsonPath, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } catch (Exception e) {
            jsonOk = false;
            System.err.println("SettingsService save JSON failed: " + e.getMessage());
        } finally {
            if (tmp != null) { try { Files.deleteIfExists(tmp); } catch (Exception ignored) {} }
        }

        // Mirror to Preferences (migration / fallback). Portable mode is
        // self-contained: never mirror or fall back to Preferences there.
        // Only mirror a SUCCESSFUL JSON write: callers keep the old live config
        // when saveTo returns false, so the mirror must not resurrect the values
        // the user was told were not saved.
        if (prefs != null && jsonOk) {
            prefs.putInt("lowBatteryThreshold", cfg.lowBatteryThreshold);
        prefs.putInt("criticalBatteryThreshold", cfg.criticalBatteryThreshold);
        prefs.putInt("dimPercent", cfg.dimPercent);
        prefs.putBoolean("autoStart", cfg.autoStart);
        prefs.putInt("autoSaverAtPercent", cfg.autoSaverAtPercent);
        prefs.putInt("chargeLimitPercent", cfg.chargeLimitPercent);
        prefs.putBoolean("chargeLimitEnabled", cfg.chargeLimitEnabled);
        prefs.putInt("hotkeyModifiers", cfg.hotkeyModifiers);
        prefs.putInt("hotkeyVk", cfg.hotkeyVk);
        prefs.putBoolean("idleDimmingEnabled", cfg.idleDimmingEnabled);
        prefs.putInt("idleMinutes", cfg.idleMinutes);
        prefs.putBoolean("updateCheckEnabled", cfg.updateCheckEnabled);
        prefs.put("updateRepoSlug", cfg.updateRepoSlug);
        prefs.put("theme", cfg.theme != null ? cfg.theme : "Dark");
        prefs.putBoolean("ecoQosEnabled", cfg.ecoQosEnabled);
            prefs.put("ecoQosWhitelistStr", cfg.ecoQosWhitelistStr != null ? cfg.ecoQosWhitelistStr : "");
            try { prefs.flush(); } catch (Exception ignored) {}
        }
        return jsonOk;
    }

    private static Config loadFromJson(Path path) {
        try {
            if (Files.isRegularFile(path)) return fromJson(Files.readString(path));
        } catch (java.io.IOException ignored) {}
        return null;
    }

    // Minimal JSON without external dep - only flat fields, no nesting.
    // Package-private for round-trip testing.
    static String toJson(Config c) {
        return "{\n" +
                "  \"lowBatteryThreshold\": " + c.lowBatteryThreshold + ",\n" +
                "  \"criticalBatteryThreshold\": " + c.criticalBatteryThreshold + ",\n" +
                "  \"dimPercent\": " + c.dimPercent + ",\n" +
                "  \"autoStart\": " + c.autoStart + ",\n" +
                "  \"autoSaverAtPercent\": " + c.autoSaverAtPercent + ",\n" +
                "  \"chargeLimitPercent\": " + c.chargeLimitPercent + ",\n" +
                "  \"chargeLimitEnabled\": " + c.chargeLimitEnabled + ",\n" +
                "  \"hotkeyModifiers\": " + c.hotkeyModifiers + ",\n" +
                "  \"hotkeyVk\": " + c.hotkeyVk + ",\n" +
                "  \"idleDimmingEnabled\": " + c.idleDimmingEnabled + ",\n" +
                "  \"idleMinutes\": " + c.idleMinutes + ",\n" +
                "  \"updateCheckEnabled\": " + c.updateCheckEnabled + ",\n" +
                "  \"updateRepoSlug\": \"" + esc(c.updateRepoSlug) + "\",\n" +
                "  \"theme\": \"" + esc(c.theme) + "\",\n" +
                "  \"ecoQosEnabled\": " + c.ecoQosEnabled + ",\n" +
                "  \"ecoQosWhitelistStr\": \"" + esc(c.ecoQosWhitelistStr) + "\"\n" +
                "}";
    }

    static Config fromJson(String json) {
        if (json == null) return null;
        String trimmed = json.trim();
        // A UTF-8 BOM (Notepad) survives trim() and would reject the whole config.
        if (!trimmed.isEmpty() && trimmed.charAt(0) == '\uFEFF') trimmed = trimmed.substring(1).trim();
        // Empty/truncated/non-object JSON must fall back to Preferences/defaults,
        // not silently become a config full of default values.
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null;
        try {
            Config c = new Config();
            c.lowBatteryThreshold = extractInt(json, "lowBatteryThreshold", c.lowBatteryThreshold);
            c.criticalBatteryThreshold = extractInt(json, "criticalBatteryThreshold", c.criticalBatteryThreshold);
            c.dimPercent = extractInt(json, "dimPercent", c.dimPercent);
            c.autoStart = extractBool(json, "autoStart", c.autoStart);
            c.autoSaverAtPercent = extractInt(json, "autoSaverAtPercent", c.autoSaverAtPercent);
            c.chargeLimitPercent = extractInt(json, "chargeLimitPercent", c.chargeLimitPercent);
            c.chargeLimitEnabled = extractBool(json, "chargeLimitEnabled", c.chargeLimitEnabled);
            c.hotkeyModifiers = extractInt(json, "hotkeyModifiers", c.hotkeyModifiers);
            c.hotkeyVk = extractInt(json, "hotkeyVk", c.hotkeyVk);
            c.idleDimmingEnabled = extractBool(json, "idleDimmingEnabled", c.idleDimmingEnabled);
            c.idleMinutes = extractInt(json, "idleMinutes", c.idleMinutes);
            c.updateCheckEnabled = extractBool(json, "updateCheckEnabled", c.updateCheckEnabled);
            c.updateRepoSlug = extractString(json, "updateRepoSlug", c.updateRepoSlug);
            // Old builds persisted a REPLACE_ME placeholder: migrate it instead of
            // leaving "check for updates" permanently refusing the slug.
            if (c.updateRepoSlug == null || c.updateRepoSlug.isBlank()
                    || c.updateRepoSlug.contains("REPLACE_ME")) {
                c.updateRepoSlug = com.batterysaver.constants.AppConstants.GITHUB_REPO;
            }
            c.theme = extractString(json, "theme", c.theme);
            c.ecoQosEnabled = extractBool(json, "ecoQosEnabled", c.ecoQosEnabled);
            c.ecoQosWhitelistStr = extractString(json, "ecoQosWhitelistStr", c.ecoQosWhitelistStr);
            clamp(c);
            return c;
        } catch (Exception e) {
            return null;
        }
    }

    /** Keep every numeric setting in its supported range, wherever it came from. */
    private static void clamp(Config c) {
        c.lowBatteryThreshold = clampInt(c.lowBatteryThreshold, 0, 100);
        c.criticalBatteryThreshold = clampInt(c.criticalBatteryThreshold, 0, 100);
        if (c.criticalBatteryThreshold > c.lowBatteryThreshold) c.criticalBatteryThreshold = c.lowBatteryThreshold;
        c.dimPercent = clampInt(c.dimPercent, 0, 100);
        c.autoSaverAtPercent = clampInt(c.autoSaverAtPercent, 0, 60);
        c.chargeLimitPercent = clampInt(c.chargeLimitPercent, 60, 100);
        c.idleMinutes = clampInt(c.idleMinutes, 1, 60);
        c.hotkeyVk = clampInt(c.hotkeyVk, 0, 255);
        c.hotkeyModifiers = clampInt(c.hotkeyModifiers, 0, 15);
        // A bare-key hotkey (no modifiers) would fire while typing anywhere.
        if (c.hotkeyModifiers == 0 || c.hotkeyVk == 0) {
            c.hotkeyModifiers = 0x0003; // Ctrl+Alt
            c.hotkeyVk = 0x42;          // B
        }
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : Math.min(v, max);
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\' -> b.append("\\\\");
                case '"' -> b.append("\\\"");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
                }
            }
        }
        return b.toString();
    }

    private static int extractInt(String json, String key, int def) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        if (!m.find()) return def;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            // One out-of-range value must not discard the whole config.
            return def;
        }
    }
    private static boolean extractBool(String json, String key, boolean def) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
    }
    private static String extractString(String json, String key, String def) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        if (!m.find()) return def;
        // Single-pass unescape: chained replace() mangled sequences like \\\"
        String raw = m.group(1);
        StringBuilder b = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch != '\\' || i + 1 >= raw.length()) { b.append(ch); continue; }
            char n = raw.charAt(++i);
            switch (n) {
                case '"' -> b.append('"');
                case '\\' -> b.append('\\');
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'u' -> {
                    if (i + 4 < raw.length()) {
                        try { b.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16)); i += 4; }
                        catch (NumberFormatException e) { b.append("\\u"); }
                    } else b.append("\\u");
                }
                default -> b.append(n);
            }
        }
        return b.toString();
    }

    /** For hotkey display: e.g. 0x0003 + 0x42 -> "Ctrl+Alt+B" */
    public static String hotkeyToString(int modifiers, int vk) {
        StringBuilder sb = new StringBuilder();
        if ((modifiers & 0x0002) != 0) sb.append("Ctrl+");
        if ((modifiers & 0x0001) != 0) sb.append("Alt+");
        if ((modifiers & 0x0004) != 0) sb.append("Shift+");
        if ((modifiers & 0x0008) != 0) sb.append("Win+");
        // vk to char
        if (vk >= 0x41 && vk <= 0x5A) sb.append((char) vk);
        else if (vk >= 0x70 && vk <= 0x87) sb.append("F").append(vk - 0x6F);
        else sb.append("VK_").append(vk);
        return sb.toString();
    }
}
