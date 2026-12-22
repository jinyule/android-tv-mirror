package com.jinyule.mirror.receiver;

import java.util.Arrays;
import java.util.List;

/**
 * 测试用：把 {@link DeviceInfo} 问到的网卡换成固定的列表，结果不看跑测试的机器连着什么网（枚举真网卡在有的机器上还很慢）。
 * 用完在 {@code @After} 里 {@link #restore()}。
 */
final class FixedNics {
    private FixedNics() {}

    /** 每项 {网卡名, 地址}；一项都不给就是没有地址。 */
    static void set(final String[]... nics) {
        DeviceInfo.nicSource = new DeviceInfo.NicSource() {
            @Override
            public void list(List<String[]> out) {
                out.addAll(Arrays.asList(nics));
            }
        };
    }

    /** 一块 Wi‑Fi 网卡、一个地址。 */
    static void wifi() {
        set(new String[] {"wlan0", "10.0.0.98"});
    }

    static void restore() {
        DeviceInfo.nicSource = DeviceInfo.SYSTEM_NICS;
    }
}
