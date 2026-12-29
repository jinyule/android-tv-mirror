package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 走真实代理和 Parcel，服务侧只使用内存 Runner。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class TimeoutReadbackTest {
    private static final class Endpoint extends Binder {
        boolean legacy;
        boolean empty;
        String sample = "0";
        int writes;

        final ShellOps ops = new ShellOps(argv -> {
            if ("get".equals(argv.get(1))) return new ShellOps.Result(0, sample);
            writes++;
            return new ShellOps.Result(0, "");
        }, "com.example.fake");

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            boolean old = code == IBinder.FIRST_CALL_TRANSACTION + 22;
            if (!old && (legacy || code != IBinder.FIRST_CALL_TRANSACTION + 32)) return false;
            data.enforceInterface(IVdService.DESCRIPTOR);
            String target = data.readString();
            if (empty) return true;
            reply.writeNoException();
            try {
                if (old) reply.writeInt(ops.putConnectionTimeout(target) ? 1 : 0);
                else reply.writeString(ops.putConnectionTimeoutReadback(target));
            } catch (Exception ignored) {
                if (old) reply.writeInt(0);
                else reply.writeString(null);
            }
            return true;
        }
    }

    @Test public void bothGenerationsUseExactlyOneWrite() throws RemoteException {
        for (boolean legacy : new boolean[]{false, true}) {
            Endpoint endpoint = new Endpoint();
            endpoint.legacy = legacy;
            IVdService remote = IVdService.Stub.asInterface(endpoint);
            assertTrue(remote.putConnectionTimeout("0"));
            endpoint.sample = "00";
            assertFalse(remote.putConnectionTimeout("0"));
            assertEquals(legacy ? null : "00", TimeoutReadback.put(remote, "0"));
            endpoint.sample = "null";
            assertEquals("null", TimeoutReadback.put(remote, null));
            assertEquals(legacy ? null : "null", TimeoutReadback.put(remote, "0"));
            assertEquals(5, endpoint.writes);
        }
    }

    @Test public void missingReplyOrFailedReadCannotConfirmDeletionOrTriggerFallback() throws RemoteException {
        assertNull(TimeoutReadback.put(new IVdService.Default(), null));
        Endpoint endpoint = new Endpoint();
        IVdService remote = IVdService.Stub.asInterface(endpoint);
        endpoint.empty = true;
        assertNull(TimeoutReadback.put(remote, null));
        assertEquals(0, endpoint.writes);
        endpoint.empty = false;
        endpoint.sample = "bad";
        assertNull(TimeoutReadback.put(remote, null));
        assertEquals(1, endpoint.writes);
    }
}
