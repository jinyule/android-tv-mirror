package com.jinyule.mirror.proto;

import java.util.Locale;

/**
 * 电视给人看的名字：「电视名-短号」，例如「客厅电视-7F3A」。短号是 tvId 去掉连字符后的前 4 位大写，
 * 电视和手机各自从同一个 tvId 算出来，两边一定一样，不改协议；发现应答和 HELLO_ACK 里的 name 仍是不带短号的电视名。
 *
 * <p>只用来显示和对照，不能当身份用（4 位可能撞；认电视仍用完整 tvId）。没有 tvId（老电视、手动输入地址）时只有电视名。
 * 纯 Java 8，不依赖 Android（两端共用，JVM 单测）。
 */
public final class TvLabel {
    /** 短号的位数。 */
    public static final int CODE_CHARS = 4;

    private TvLabel() {}

    /** 短号；tvId 不合法或不够长时返回空串。 */
    public static String code(String tvId) {
        if (!ProtocolFields.isValidTvId(tvId)) return "";
        String s = tvId.replace("-", "");
        return s.length() < CODE_CHARS ? "" : s.substring(0, CODE_CHARS).toUpperCase(Locale.ROOT);
    }

    /** 「电视名-短号」；没有短号时就是电视名，电视名为空时只有短号。 */
    public static String full(String name, String tvId) {
        String n = name == null ? "" : name.trim();
        String c = code(tvId);
        if (c.isEmpty()) return n;
        return n.isEmpty() ? c : n + "-" + c;
    }
}
