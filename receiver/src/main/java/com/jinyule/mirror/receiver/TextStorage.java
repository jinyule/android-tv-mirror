package com.jinyule.mirror.receiver;

import android.content.Context;
import android.content.SharedPreferences;

/** 一小段文字的存取（记住的手机、发现码令牌）。单测用内存实现。 */
interface TextStorage {
    /** 没存过返回 null。 */
    String load();

    void save(String text);

    /** 同上，写进闪存才返回；会等磁盘，不能在主线程调。 */
    void saveNow(String text);

    /** 存在应用私有的 SharedPreferences 里（清单关了备份）。 */
    final class Prefs implements TextStorage {
        private static final String KEY = "text";
        private final SharedPreferences sp;

        Prefs(Context ctx, String file) {
            sp = ctx.getApplicationContext().getSharedPreferences(file, Context.MODE_PRIVATE);
        }

        @Override
        public String load() {
            return sp.getString(KEY, null);
        }

        @Override
        public void save(String text) {
            sp.edit().putString(KEY, text).apply();
        }

        @android.annotation.SuppressLint("ApplySharedPref")
        @Override
        public void saveNow(String text) {
            if (!sp.edit().putString(KEY, text).commit()) android.util.Log.w("TextStorage", "没存进去");
        }
    }

    /** 不存盘。 */
    final class Memory implements TextStorage {
        private String text;

        @Override
        public String load() {
            return text;
        }

        @Override
        public void save(String t) {
            text = t;
        }

        @Override
        public void saveNow(String t) {
            text = t;
        }
    }
}
