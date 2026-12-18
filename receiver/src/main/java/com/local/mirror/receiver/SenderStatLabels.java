package com.local.mirror.receiver;

import java.util.HashMap;
import java.util.Map;

/** A3 详细档：手机 STATS 字段的中文名（不认识的字段原样显示）。 */
final class SenderStatLabels {
    private static final Map<String, String> LABELS = new HashMap<String, String>();

    static {
        LABELS.put("mode", "模式");
        LABELS.put("bitrate", "目标码率");
        LABELS.put("sendBps", "发送速率");
        LABELS.put("sentBytes", "已发字节");
        LABELS.put("inflightBytes", "在途字节");
        LABELS.put("netDelayMs", "网络排队ms");
        LABELS.put("rttMs", "往返ms");
        LABELS.put("congested", "拥塞中");
        LABELS.put("encDropped", "编码丢帧");
        LABELS.put("audioDropped", "丢音频");
        LABELS.put("congestionEvents", "拥塞次数");
    }

    private SenderStatLabels() {}

    static String label(String key) {
        String l = LABELS.get(key);
        return l != null ? l : key;
    }
}
