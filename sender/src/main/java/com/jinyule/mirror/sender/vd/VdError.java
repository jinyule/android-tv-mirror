package com.jinyule.mirror.sender.vd;

import android.os.DeadObjectException;
import android.os.RemoteException;

import java.lang.reflect.InvocationTargetException;

/**
 * 虚拟屏模式的错误分类（WP-V-design.md 第 7 节）。ServiceSpecificException 对 App 是隐藏 API，所以 shell 侧把
 * {@link #code} 编进 IllegalStateException 的消息（{@link #encode}，binder 会原样带回消息），App 侧用
 * {@link #classify} / {@link #decode} 取回，按它决定提示和降级。
 */
public enum VdError {
    SHIZUKU_NOT_RUNNING(1, "Shizuku 没有运行", true),
    NO_PERMISSION(2, "镜投没有获得 Shizuku 授权", false),
    SERVICE_DIED(3, "虚拟屏服务已退出", true),
    SERVICE_TIMEOUT(4, "虚拟屏服务启动超时", true),
    SERVICE_MISMATCH(5, "虚拟屏服务版本不一致", true),
    NO_DISPLAY(10, "还没有建立虚拟屏", false),
    CREATE_DISPLAY_FAILED(11, "建立虚拟屏失败", true),
    APP_NOT_FOUND(12, "找不到这个应用或它没有启动入口", false),
    START_APP_FAILED(13, "无法在虚拟屏上启动应用", true),
    MOVE_FAILED(14, "无法把应用移回手机", false),
    AUDIO_UNSUPPORTED(20, "这台手机的系统不支持只采集该应用的声音", false),
    AUDIO_POLICY_FAILED(21, "注册声音采集策略失败", false),
    AUDIO_RECORD_FAILED(22, "声音采集失败", false),
    AUDIO_PIPE_BROKEN(23, "声音回传中断", false),
    INJECT_FAILED(30, "无法把操作传给虚拟屏", false),
    HIDDEN_API(40, "系统接口与预期不符（系统版本或厂商改动）", false),
    SECURITY(41, "权限不足（服务不是以 shell 身份运行？）", false),
    UNKNOWN(99, "未知错误", false);

    public final int code;
    public final String message;
    /** 重试（重新绑定服务、重建虚拟屏）可能有用。 */
    public final boolean retryable;

    VdError(int code, String message, boolean retryable) {
        this.code = code;
        this.message = message;
        this.retryable = retryable;
    }

    public static VdError fromCode(int code) {
        for (VdError e : values()) {
            if (e.code == code) return e;
        }
        return UNKNOWN;
    }

    /** 把异常归类：跨进程异常按消息里的错误码，反射失败归 HIDDEN_API，binder 断了归 SERVICE_DIED。 */
    public static VdError classify(Throwable t) {
        for (int depth = 0; t != null && depth < 8; depth++) {
            if (t instanceof VdException) return ((VdException) t).error;
            if (t instanceof IllegalStateException) {
                VdError d = decode(t.getMessage());
                if (d != null) return d;
            }
            if (t instanceof InvocationTargetException) {
                t = ((InvocationTargetException) t).getTargetException();
                continue;
            }
            if (t instanceof ClassNotFoundException || t instanceof NoSuchMethodException
                    || t instanceof NoSuchFieldException || t instanceof IllegalAccessException
                    || t instanceof InstantiationException) {
                return HIDDEN_API;
            }
            if (t instanceof SecurityException) return SECURITY;
            if (t instanceof DeadObjectException || t instanceof RemoteException) return SERVICE_DIED;
            if (t.getCause() == null || t.getCause() == t) break;
            t = t.getCause();
        }
        return UNKNOWN;
    }

    /** 跨进程消息前缀：{@code VdError#<code>: <说明>}。 */
    static final String PREFIX = "VdError#";

    public static String encode(VdError e, String detail) {
        return PREFIX + e.code + ": " + (detail == null ? e.message : detail);
    }

    /** 从跨进程异常消息里取错误码，不是本格式时返回 null。 */
    public static VdError decode(String msg) {
        if (msg == null || !msg.startsWith(PREFIX)) return null;
        int end = msg.indexOf(':', PREFIX.length());
        if (end < 0) end = msg.length();
        try {
            return fromCode(Integer.parseInt(msg.substring(PREFIX.length(), end).trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 跨进程消息里的说明部分（去掉前缀），不是本格式时原样返回。 */
    public static String detailOf(String msg) {
        if (decode(msg) == null) return msg;
        int i = msg.indexOf(':', PREFIX.length());
        return i < 0 ? "" : msg.substring(i + 1).trim();
    }

    /** 带上下文的异常（shell 侧内部用，出 binder 前用 encode 转成 IllegalStateException）。 */
    public static final class VdException extends Exception {
        public final VdError error;

        public VdException(VdError error, String detail) {
            super(detail == null ? error.message : error.message + "：" + detail);
            this.error = error;
        }

        public VdException(VdError error, String detail, Throwable cause) {
            super(detail == null ? error.message : error.message + "：" + detail, cause);
            this.error = error;
        }
    }
}
