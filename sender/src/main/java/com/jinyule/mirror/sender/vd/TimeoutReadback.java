package com.jinyule.mirror.sender.vd;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/** 可选的授权超时读回事务。旧助手没有这个事务，但支持原有的布尔写接口。 */
public final class TimeoutReadback {
    private TimeoutReadback() {}

    /**
     * AIDL 生成的代理不暴露 transact 的返回值。只有明确未实现才降级一次。
     * 已受理后的异常、空应答或非法值不能重发，也不能解释成成功删除。
     */
    public static String put(IVdService service, String value) throws RemoteException {
        IBinder binder = service.asBinder();
        if (binder == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IVdService.DESCRIPTOR);
            data.writeString(value);
            if (!binder.transact(IVdService.Stub.TRANSACTION_putConnectionTimeoutReadback, data, reply, 0)) {
                return service.putConnectionTimeout(value) ? String.valueOf(value) : null;
            }
            if (reply.dataAvail() == 0) return null;
            reply.readException();
            String back = reply.readString();
            return "null".equals(back) || ShellOps.validTimeout(back) ? back : null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
