package com.local.mirror.sender.adb;

import java.security.MessageDigest;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只识别镜投自己的无线调试记录。匹配条件是历史指纹，或 dumpsys 中的精确设备名。 */
public final class AdbPairingCleanup {
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){15}");
    private static final Pattern PUBLIC_KEY = Pattern.compile("[A-Za-z0-9+/]{300,}={0,2}");

    private AdbPairingCleanup() {
    }

    /** Android ADB 的指纹是 mincrypt 公钥二进制的 MD5，显示为大写冒号十六进制。 */
    public static String fingerprint(String adbPublicKey) {
        if (adbPublicKey == null) return null;
        String[] fields = adbPublicKey.trim().split("\\s+");
        if (fields.length == 0 || fields[0].isEmpty()) return null;
        try {
            byte[] key = java.util.Base64.getDecoder().decode(fields[0]);
            byte[] digest = MessageDigest.getInstance("MD5").digest(key);
            StringBuilder out = new StringBuilder(47);
            for (int i = 0; i < digest.length; i++) {
                if (i != 0) out.append(':');
                int b = digest[i] & 0xff;
                out.append(Character.toUpperCase(Character.forDigit(b >>> 4, 16)));
                out.append(Character.toUpperCase(Character.forDigit(b & 15, 16)));
            }
            return out.toString();
        } catch (IllegalArgumentException | java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /** 从 dumpsys adb 中取出同一行带有精确名字的指纹或公钥。 */
    public static Set<String> fingerprintsForExactName(String dump, String exactName) {
        Set<String> out = new LinkedHashSet<>();
        if (dump == null || exactName == null || exactName.isEmpty()) return out;
        String[] lines = dump.split("\\R");
        for (String line : lines) {
            if (!containsExactToken(line, exactName)) continue;
            Matcher f = FINGERPRINT.matcher(line);
            while (f.find()) out.add(f.group().toUpperCase(java.util.Locale.US));
            Matcher key = PUBLIC_KEY.matcher(line);
            while (key.find()) {
                String fp = fingerprint(key.group());
                if (fp != null) out.add(fp);
            }
        }
        return out;
    }

    private static boolean containsExactToken(String line, String name) {
        int from = 0;
        while ((from = line.indexOf(name, from)) >= 0) {
            int end = from + name.length();
            boolean left = from == 0 || !isNameChar(line.charAt(from - 1));
            boolean right = end == line.length() || !isNameChar(line.charAt(end));
            if (left && right) return true;
            from = end;
        }
        return false;
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '@' || c == '.' || c == '-';
    }
}
