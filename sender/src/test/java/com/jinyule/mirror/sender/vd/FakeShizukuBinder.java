package com.jinyule.mirror.sender.vd;

import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.List;

/**
 * 单测用的假 Shizuku 服务端 binder（检视 M1 的复现思路）：可以让它死掉、迟到地投递死亡通知、在 ping 时插入别的事件。
 * transact 一律成功并写空回复，所以 attachApplication 会「发出去」；握手回复由测试用 {@link ShizukuTestHooks} 模拟。
 */
public final class FakeShizukuBinder implements IBinder {
    private boolean alive = true;
    /**
     * 本地记下的「已经死了」（死亡通知送到后才变）。和 AOSP BpBinder 一样：服务端死了但通知还没到时
     * {@link #isBinderAlive()} 仍是 true，只有 ping 能发现（复检 R1）。
     */
    private boolean deathKnown;
    /** 当前挂着的死亡通知。 */
    private final List<DeathRecipient> linked = new ArrayList<>();
    /** 挂过的全部死亡通知（含已经 unlink 的），用来模拟「已经派发、晚到」的回调。 */
    private final List<DeathRecipient> ever = new ArrayList<>();
    /** 服务端对授权查询（checkSelfPermission）的回答；回前台时镜投会重新查一次。 */
    public boolean granted = true;
    /** ping 的次数（看同一代的探活有没有合并）。 */
    public final java.util.concurrent.atomic.AtomicInteger pings = new java.util.concurrent.atomic.AtomicInteger();
    /** 不为 null 时 ping 卡在这里，直到放行（模拟服务端 binder 线程忙，复检 R3）。 */
    public volatile java.util.concurrent.CountDownLatch pingGate;
    /** 已经有 ping 卡住了。 */
    public final java.util.concurrent.CountDownLatch pingStarted = new java.util.concurrent.CountDownLatch(1);
    /** ping 时先执行（模拟 ping 进行中另一个线程换了 binder）。 */
    public Runnable onPing;

    public static FakeShizukuBinder dead() {
        FakeShizukuBinder b = new FakeShizukuBinder();
        b.alive = false;
        b.deathKnown = true;
        return b;
    }

    /** 服务端退出：活着的死亡通知都收到回调。 */
    public void kill() {
        alive = false;
        deathKnown = true;
        for (DeathRecipient r : new ArrayList<>(linked)) r.binderDied();
    }

    /** 服务端已经退出，但死亡通知还没送到（镜投进程被冻结时）：本地仍以为活着，ping 不通。 */
    public void killSilently() {
        alive = false;
    }

    /** 迟到的死亡通知：已经 unlink 的也回调一次。 */
    public void deliverLateDeath() {
        alive = false;
        deathKnown = true;
        for (DeathRecipient r : new ArrayList<>(ever)) r.binderDied();
    }

    @Override public String getInterfaceDescriptor() { return "moe.shizuku.server.IShizukuService"; }

    @Override public boolean pingBinder() {
        pings.incrementAndGet();
        java.util.concurrent.CountDownLatch gate = pingGate;
        if (gate != null) {
            pingStarted.countDown();
            try {
                if (!gate.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("ping 一直没放行");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        if (onPing != null) onPing.run();
        return alive;
    }

    @Override public boolean isBinderAlive() { return !deathKnown; }

    @Override public IInterface queryLocalInterface(String descriptor) { return null; }

    @Override public void dump(FileDescriptor fd, String[] args) {}

    @Override public void dumpAsync(FileDescriptor fd, String[] args) {}

    @Override public boolean transact(int code, Parcel data, Parcel reply, int flags) {
        if (reply != null) {
            reply.writeNoException();
            reply.writeInt(granted ? 1 : 0);
            reply.setDataPosition(0);
        }
        return true;
    }

    @Override public void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException {
        if (!alive) throw new DeadObjectException();
        linked.add(recipient);
        ever.add(recipient);
    }

    @Override public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
        return linked.remove(recipient);
    }
}
