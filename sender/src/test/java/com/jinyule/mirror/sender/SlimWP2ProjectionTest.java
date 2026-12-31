package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import com.jinyule.mirror.sender.VdBuiltinUi.Engine;
import com.jinyule.mirror.sender.VdBuiltinUi.Notif;
import com.jinyule.mirror.sender.VdBuiltinUi.State;
import com.jinyule.mirror.sender.vd.VdRoute;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairError;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairMode;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairSession;

import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class SlimWP2ProjectionTest {
    @Test public void setupAndRouteUseOnePublication() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
        VdPages pages = new VdPages(activity, new PhoneUi(activity, PhoneColors.DAY));
        pages.qrTvsOverride = Collections.emptyList();
        AtomicInteger reads = new AtomicInteger();
        State ready = new VdBuiltinUi.Builder().paired(true).helper(VdBuiltinUi.Helper.READY).build();
        State lost = new VdBuiltinUi.Builder().build();
        Engine engine = (Engine) Proxy.newProxyInstance(Engine.class.getClassLoader(), new Class<?>[]{Engine.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "available" -> true;
                    case "state" -> reads.getAndIncrement() == 0 ? ready : lost;
                    default -> throw new AssertionError(method);
                });
        pages.useEngine(engine, new VdBuiltinUi.Sys(true, true, VdRoute.Wd.ON));
        VdSetupPages.Model model = pages.builtinModel();
        assertSame(ready, model.s());
        assertEquals(VdRoute.Route.READY_HELPER, model.route());
        assertEquals(1, reads.get());
        assertSame(lost, pages.builtinModel().s());
        assertEquals(2, reads.get());
    }

    @Test public void projectionAndRepairCopyKeepSessionBoundaries() {
        for (PairMode mode : PairMode.values()) {
            for (PairSession session : PairSession.values()) {
                for (PairError error : PairError.values()) {
                    VdBuiltinSnapshot snap = new VdBuiltinSnapshot.Builder()
                            .pairMode(mode).pairSession(session, error).qr("TV", 9876, 3, false, true, true)
                            .notifUsable(VdBuiltinSnapshot.NotifUsable.CHANNEL_OFF)
                            .hotspot(VdBuiltinSnapshot.Tri.OFF).noExpiryReadFailed(true)
                            .noExpiry(VdBuiltinSnapshot.NoExpiry.ON_UNVERIFIED, 2).build();
                    State s = VdBuiltinUi.from(snap, Notif.OK);
                    boolean active = session == PairSession.TV_PENDING || mode == PairMode.QR
                            && (session == PairSession.WAITING || session == PairSession.FOUND
                            || session == PairSession.WORKING || session == PairSession.ERROR
                            && error != PairError.NOTIF_PERMISSION && error != PairError.NOTIF_OFF);
                    assertEquals(active ? "TV" : null, s.qrTv);
                    assertEquals(active ? 9876 : 0, s.qrDeadline);
                    assertEquals(active ? 3 : 0, s.qrKicks);
                    assertEquals(active, s.qrLocked);
                    assertEquals(active, s.qrForeign);
                    assertEquals(mode == PairMode.QR && session == PairSession.PAIRED, s.justPaired);
                    assertEquals(session == PairSession.ERROR && error == PairError.NO_WINDOW, s.askPort);
                    assertEquals(Notif.OK, s.notif);
                    assertEquals(Notif.OFF, VdBuiltinUi.from(snap, null).notif);
                    State copy = s.toBuilder().revoked(true).build();
                    assertEquals(s, copy.toBuilder().revoked(false).build());
                    assertEquals(s.hashCode(), s.toBuilder().build().hashCode());
                }
            }
        }
    }
}
