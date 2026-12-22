package com.jinyule.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;

import com.jinyule.mirror.sender.adb.AdbPairingCleanup;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通过设备自己的 IAdbManager 访问无线调试记录，不猜测 OEM 的 Binder 事务号。
 * 首选反射调用接口方法；方法拿不到时只用设备 Stub 里 TRANSACTION_* 常量的实际值 transact；
 * 两者都拿不到就视为不可用，调用方一条都不删。任何情况下都不按写死的数字 transact。
 * 只在助手进程（shell 身份的 app_process）里使用，反射隐藏接口是有意为之。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
public final class AdbManagerBridge {
    private static final String SERVICE = "adb";
    private static final String DESCRIPTOR = "android.debug.IAdbManager";
    private final IBinder binder;
    private final Object manager;
    private final Method getMethod;
    private final Method unpairMethod;
    private final int getTransaction;
    private final int unpairTransaction;
    private final Parcelable.Creator<?> deviceCreator;
    private final Class<?> deviceClass;

    private AdbManagerBridge(IBinder binder, Object manager, Method getMethod, Method unpairMethod,
            int getTransaction, int unpairTransaction, Class<?> deviceClass, Parcelable.Creator<?> deviceCreator) {
        this.binder = binder;
        this.manager = manager;
        this.getMethod = getMethod;
        this.unpairMethod = unpairMethod;
        this.getTransaction = getTransaction;
        this.unpairTransaction = unpairTransaction;
        this.deviceClass = deviceClass;
        this.deviceCreator = deviceCreator;
    }

    /** 反射失败时返回不可用对象，调用方必须按不可用处理。 */
    public static AdbManagerBridge open() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, SERVICE);
            if (binder == null) return unavailable();
            Class<?> stub = Class.forName("android.debug.IAdbManager$Stub");
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            Object manager = asInterface.invoke(null, binder);
            if (manager == null) return unavailable();
            Method get = findMethod(manager.getClass(), "getPairedDevices");
            Method unpair = findMethod(manager.getClass(), "unpairDevice", String.class);
            int getTx = transaction(stub, "TRANSACTION_getPairedDevices");
            int unpairTx = transaction(stub, "TRANSACTION_unpairDevice");
            Class<?> deviceClass = Class.forName("android.debug.FingerprintAndPairDevice");
            Parcelable.Creator<?> creator = creator(deviceClass);
            return new AdbManagerBridge(binder, manager, get, unpair, getTx, unpairTx, deviceClass, creator);
        } catch (Throwable ignored) {
            return unavailable();
        }
    }

    private static AdbManagerBridge unavailable() {
        return new AdbManagerBridge(null, null, null, null, -1, -1, null, null);
    }

    public static AdbManagerBridge unavailableForTest() {
        return unavailable();
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... args) {
        try {
            return type.getMethod(name, args);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static int transaction(Class<?> stub, String name) {
        try {
            Field f = stub.getDeclaredField(name);
            f.setAccessible(true);
            return f.getInt(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -1;
        }
    }

    private static Parcelable.Creator<?> creator(Class<?> type) {
        try {
            Field f = type.getDeclaredField("CREATOR");
            f.setAccessible(true);
            Object v = f.get(null);
            return v instanceof Parcelable.Creator ? (Parcelable.Creator<?>) v : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** 返回指纹到设备名。接口本身不可用时返回 null，系统确实没有记录时返回空 map。 */
    public Map<String, String> pairedDevices() {
        try {
            Object value;
            if (getMethod != null) {
                value = getMethod.invoke(manager);
            } else if (binder != null && getTransaction > 0 && deviceClass != null && deviceCreator != null) {
                value = transactGet();
            } else {
                return null;
            }
            Map<String, String> out = new LinkedHashMap<>();
            if (value instanceof Map) {
                // 个别版本返回 Map<指纹, PairDevice>。
                for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                    if (!(e.getKey() instanceof String)) continue;
                    String fp = AdbPairingCleanup.recordFingerprint((String) e.getKey(), text(e.getValue(), "guid"));
                    String name = text(e.getValue(), "name");
                    if (fp != null) out.put(fp, name == null ? "" : name);
                }
                return out;
            }
            if (value != null && !value.getClass().isArray()) return null;
            int n = value == null ? 0 : Array.getLength(value);
            for (int i = 0; i < n; i++) {
                Object entry = Array.get(value, i);
                Object device = field(entry, "device");
                // 真机（Android 16）上 keyFingerprint 装的是整把公钥，冒号指纹在 device.guid 里；两种都认。
                String fp = AdbPairingCleanup.recordFingerprint(text(entry, "keyFingerprint"), text(device, "guid"));
                String name = text(device, "name");
                if (fp != null) out.put(fp, name == null ? "" : name);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 调用设备接口删除指定指纹，接口和实际事务号都不可用时返回 false。 */
    public boolean unpair(String fingerprint) {
        try {
            if (unpairMethod != null) {
                unpairMethod.invoke(manager, fingerprint);
                return true;
            }
            if (binder == null || unpairTransaction <= 0) return false;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(DESCRIPTOR);
                data.writeString(fingerprint);
                if (!binder.transact(unpairTransaction, data, reply, 0)) return false;
                reply.readException();
                return true;
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object transactGet() throws Exception {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!binder.transact(getTransaction, data, reply, 0)) return null;
            reply.readException();
            // createTypedArray reads the count from the framework parcel, unlike readTypedArray which needs a pre-sized array.
            return reply.createTypedArray((Parcelable.Creator) deviceCreator);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static Object field(Object object, String name) {
        if (object == null) return null;
        try {
            Field f = object.getClass().getField(name);
            return f.get(object);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            try {
                Field f = object.getClass().getDeclaredField(name);
                f.setAccessible(true);
                return f.get(object);
            } catch (ReflectiveOperationException | RuntimeException ignoredAgain) {
                return null;
            }
        }
    }

    private static String text(Object object, String name) {
        Object value = field(object, name);
        return value instanceof String ? (String) value : null;
    }
}
