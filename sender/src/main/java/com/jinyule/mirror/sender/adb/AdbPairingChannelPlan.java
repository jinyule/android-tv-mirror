/*
 * 思路来自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingNotifier.kt
 * 里的 PairingChannel.plan@c1d5ff108（Apache-2.0），Java 重写；频道 id 和判定按镜投的规格（IMPL-SPEC §12.10.5）改了。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.adb;

import android.app.NotificationManager;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 「配对码」频道用哪个 id（纯逻辑，JVM 单测见 AdbPairingNotifCheckTest）。
 * 频道的重要程度建好后 App 改不了：旧的建得不够高、用户也没动过（厂商默认调低一类），就换下一个 id 重建；
 * 用户自己调低或关掉的不改回去，交给页面提示（V46）。POC 用过的 {@link #LEGACY} 见到就删。
 */
public final class AdbPairingChannelPlan {
    /** 用过的 id，越往后越新；新装的用第一个。 */
    public static final List<String> IDS = Collections.unmodifiableList(Arrays.asList("pairing_code", "pairing_code_2"));
    /** POC（WP-POC-inapp-adb）建过的频道。 */
    public static final String LEGACY = "adb_pairing_alert";

    /** 现有频道的情况：id → {重要程度, 用户改过没有}。 */
    public static final class Existing {
        public final int importance;
        public final boolean userSet;

        public Existing(int importance, boolean userSet) {
            this.importance = importance;
            this.userSet = userSet;
        }
    }

    /** 结论：用哪个 id；要不要新建；要删掉哪些旧的。 */
    public static final class Plan {
        public final String id;
        public final boolean create;
        public final List<String> delete;

        Plan(String id, boolean create, List<String> delete) {
            this.id = id;
            this.create = create;
            this.delete = delete;
        }
    }

    private AdbPairingChannelPlan() {
    }

    public static Plan plan(Map<String, Existing> existing) {
        List<String> delete = new java.util.ArrayList<>();
        if (existing.containsKey(LEGACY)) delete.add(LEGACY);
        String current = null;
        for (String id : IDS) if (existing.containsKey(id)) current = id;
        if (current == null) return new Plan(IDS.get(0), true, delete);
        Existing e = existing.get(current);
        int at = IDS.indexOf(current);
        // 比当前更旧的都删掉
        for (int i = 0; i < at; i++) if (existing.containsKey(IDS.get(i))) delete.add(IDS.get(i));
        boolean tooLow = e.importance != NotificationManager.IMPORTANCE_NONE && e.importance < NotificationManager.IMPORTANCE_HIGH;
        if (tooLow && !e.userSet && at + 1 < IDS.size()) {
            delete.add(current);
            return new Plan(IDS.get(at + 1), true, delete);
        }
        return new Plan(current, false, delete);
    }
}
