package com.jinyule.mirror.sender;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;

import com.jinyule.mirror.sender.a11y.MirrorA11yService;

/**
 * 手动步骤里提到的系统设置叫法，按这台手机自己的写。默认是 OriginOS 的「设置 › 系统管理 › 开发者选项 › 无线调试」；
 * 荣耀 MagicOS 上是「设置 › 系统和更新 › 开发人员选项 › 无线调试」，「关于手机」直接在设置首页、那一项叫「版本号」
 * （荣耀 70 真机核对）。不按机型名判断：系统设置里有「系统和更新」这个资源，就用它自己的各项原文，读不全就用默认。
 */
final class SettingsNames {
    static final SettingsNames DEFAULT = new SettingsNames(null, null, null, null, null);

    private final String system, developer, wireless, about, build;

    SettingsNames(String system, String developer, String wireless, String about, String build) {
        this.system = system;
        this.developer = developer;
        this.wireless = wireless;
        this.about = about;
        this.build = build;
    }

    /** 要加载系统设置的资源表，在后台线程调。包名和「让镜投帮你点」的服务用同一种办法找。 */
    static SettingsNames read(Context c) {
        String pkg = MirrorA11yService.resolveSettings(c);
        if (pkg == null) return DEFAULT;
        try {
            Resources r = c.getPackageManager().getResourcesForApplication(pkg);
            return new SettingsNames(string(r, pkg, "system_and_updates_settings"),
                    string(r, pkg, "development_settings_title"), string(r, pkg, "enable_adb_wireless"),
                    string(r, pkg, "about_settings"), string(r, pkg, "build_number"));
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return DEFAULT;
        }
    }

    @SuppressLint("DiscouragedApi")
    private static String string(Resources r, String pkg, String name) {
        int id = r.getIdentifier(name, "string", pkg);
        if (id == 0) return null;
        String s = r.getString(id).trim();
        return s.isEmpty() ? null : s;
    }

    /** 这台手机的叫法都读到了。 */
    boolean known() {
        return system != null && developer != null && wireless != null && about != null && build != null;
    }

    /** 到「无线调试」的路径。 */
    String wirelessPath() {
        return known() ? "设置 › " + system + " › " + developer + " › " + wireless : Copy.VD_REACT1_PATH;
    }

    /** 到「版本号」的路径。 */
    String buildPath() {
        return known() ? "设置 › " + about + " › " + build : Copy.VD_STEP2_PATH;
    }

    /** 步骤正文、标题里的叫法换成这台手机的。 */
    String text(String s) {
        return s == null || !known() ? s : s.replace("软件版本号", build).replace("开发者选项", developer);
    }
}
