package com.jinyule.mirror.sender;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/**
 * 「去打开」：带用户到能打开「桌面快捷方式」的那一页（BEHAVIOR-SPEC §54.1）。
 *
 * <p>这项权限是各家自己加的，没有公开接口能查，也没有公开的页面能直达。下面几页来自开发者文章和开源代码，换个系统版本就可能没了，
 * 所以不认品牌、不认版本号：挨个直接打开，打不开（没有这一页、不让别的 App 打开）就试下一个，最后是每部手机都有的应用信息页。
 */
final class ShortcutSettings {
    private ShortcutSettings() {
    }

    /**
     * 要试的页面，靠前的先试。
     *
     * @param direct 先试各家直达镜投权限的页面；false 时只用系统的应用信息页
     */
    static List<Intent> pages(String pkg, boolean direct) {
        List<Intent> out = new ArrayList<>();
        if (direct) {
            // vivo / iQOO：权限管理里镜投那一页；老系统在 i 管家里
            out.add(new Intent().setClassName("com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity").putExtra("packagename", pkg));
            out.add(new Intent().setClassName("com.iqoo.secure",
                    "com.iqoo.secure.safeguard.SoftPermissionDetailActivity").putExtra("packagename", pkg));
            // 小米 / Redmi / POCO：镜投的权限页，「桌面快捷方式」在「其他权限」里
            out.add(new Intent("miui.intent.action.APP_PERM_EDITOR").setPackage("com.miui.securitycenter")
                    .putExtra("extra_pkgname", pkg));
            // OPPO、华为、荣耀没查到能直达、现在还能用的页面，走应用信息页
        }
        out.add(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)));
        out.add(new Intent(Settings.ACTION_SETTINGS));
        return out;
    }

    /** @return 一页都打不开时 false */
    static boolean open(Activity a, boolean direct) {
        for (Intent page : pages(a.getPackageName(), direct)) {
            try {
                a.startActivity(page);
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                // 这部手机没有这一页，或者不让别的 App 打开：试下一个
            }
        }
        return false;
    }
}
