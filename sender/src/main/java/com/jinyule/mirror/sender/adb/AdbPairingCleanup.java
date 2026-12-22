package com.jinyule.mirror.sender.adb;

import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 只识别镜投自己的无线调试记录。删除候选必须来自镜投历史指纹，设备名只做额外核对。 */
public final class AdbPairingCleanup {
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){15}");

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

    /**
     * 从系统 getPairedDevices 的一条记录里取冒号格式指纹（大写）。优先 device.guid（系统设置删除时用的也是它），
     * 要求是冒号指纹；否则看 keyFingerprint：本身是冒号指纹就用，是公钥（「base64 名字」）就按系统算法算 MD5 指纹。
     * 都不成立返回 null，这条记录不进候选。
     */
    public static String recordFingerprint(String keyFingerprint, String guid) {
        if (guid != null && FINGERPRINT.matcher(guid.trim()).matches()) return guid.trim().toUpperCase(java.util.Locale.US);
        if (keyFingerprint == null) return null;
        String k = keyFingerprint.trim();
        if (FINGERPRINT.matcher(k).matches()) return k.toUpperCase(java.util.Locale.US);
        if (k.length() < 300) return null;
        return fingerprint(k);
    }

    /** 解析助手通过框架接口读出的 fingerprint<TAB>name 列表；null 表示助手读不到系统列表。 */
    public static Map<String, String> pairedDevices(String text) {
        if (text == null) return null;
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String line : text.split("\\R")) {
            String[] fields = line.split("\\t", 2);
            if (fields.length == 0 || !FINGERPRINT.matcher(fields[0]).matches()) continue;
            out.put(fields[0].toUpperCase(java.util.Locale.US), fields.length == 2 ? fields[1] : "");
        }
        return out;
    }

    /**
     * 删除前的归属判断：指纹必须在镜投历史里，并且此刻确实出现在系统已配对列表中、名称与镜投设备名完全一致。
     * 名称只用来加强历史指纹判断，不能单独产生候选。paired 为 null 表示读不到系统列表，一律不删。
     */
    public static boolean removable(Map<String, String> paired, Set<String> history, String fingerprint,
            String expectedName) {
        if (paired == null || history == null || fingerprint == null || expectedName == null) return false;
        String fp = fingerprint.toUpperCase(java.util.Locale.US);
        if (!FINGERPRINT.matcher(fp).matches()) return false;
        boolean inHistory = false;
        for (String h : history) {
            if (fp.equalsIgnoreCase(h)) {
                inHistory = true;
                break;
            }
        }
        if (!inHistory) return false;
        return expectedName.equals(paired.get(fp));
    }

    /** 从历史指纹里挑出本次要删的条目；skip（通常是当前钥匙）不删。 */
    public static java.util.List<String> toRemove(Map<String, String> paired, Set<String> history, String skip,
            String expectedName) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (history == null) return out;
        for (String fp : history) {
            if (fp == null || fp.equalsIgnoreCase(skip)) continue;
            if (removable(paired, history, fp, expectedName)) out.add(fp.toUpperCase(java.util.Locale.US));
        }
        return out;
    }

    /** 删除后的复核：重新读到的列表里已经没有该指纹。读不到列表时返回 false（无法确认）。 */
    public static boolean confirmedGone(Map<String, String> pairedAfter, String fingerprint) {
        return pairedAfter != null && fingerprint != null
                && !pairedAfter.containsKey(fingerprint.toUpperCase(java.util.Locale.US));
    }
}
