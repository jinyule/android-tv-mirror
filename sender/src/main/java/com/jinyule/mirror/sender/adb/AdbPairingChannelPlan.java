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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 保留最新频道。仅迁移非用户设置的低优先级频道，尊重用户降级或关闭。 */
public final class AdbPairingChannelPlan {
    /** 用过的 id，越往后越新；新装的用第一个。 */
    public static final List<String> IDS = Collections.unmodifiableList(Arrays.asList("pairing_code", "pairing_code_2"));
    public static final String LEGACY = "adb_pairing_alert";

    public static final class Existing {
        public final int importance;
        public final boolean userSet;

        public Existing(int importance, boolean userSet) {
            this.importance = importance;
            this.userSet = userSet;
        }
    }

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

    private AdbPairingChannelPlan() {}

    public static Plan plan(Map<String, Existing> existing) {
        List<String> delete = new ArrayList<>();
        if (existing.containsKey(LEGACY)) delete.add(LEGACY);
        int at = -1;
        for (int i = 0; i < IDS.size(); i++) {
            if (!existing.containsKey(IDS.get(i))) continue;
            if (at >= 0) delete.add(IDS.get(at));
            at = i;
        }
        if (at < 0) return new Plan(IDS.get(0), true, delete);
        String current = IDS.get(at);
        Existing e = existing.get(current);
        if (AdbPairingNotifCheck.channel(e.importance) == AdbPairingNotifCheck.Result.LOW
                && !e.userSet && at + 1 < IDS.size()) {
            delete.add(current);
            return new Plan(IDS.get(at + 1), true, delete);
        }
        return new Plan(current, false, delete);
    }
}
