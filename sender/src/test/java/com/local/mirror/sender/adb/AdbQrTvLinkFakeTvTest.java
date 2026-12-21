package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.PairQr;
import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.testing.FakeQrTv;

import org.junit.Test;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 接缝（今晚总集成）：Q2 的手机连接 {@link AdbQrTvLink} 对 Q1 的假电视 {@link FakeQrTv}（行为和真电视的 QrPairHub 一致）。
 * Q2 自己的单测用手写的 ServerSocket，这里换成电视那一侧写的假电视，核对两边对协议的理解一致。
 */
public class AdbQrTvLinkFakeTvTest {
    private static final String QR = "WIFI:T:ADB;S:example-session;P:Abc123def456;;";

    private static final class Rec implements QrDisplay.Events {
        final BlockingQueue<String> q = new LinkedBlockingQueue<>();

        @Override public void onShown(long ttlMs) { q.add("shown " + ttlMs); }
        @Override public void onRefused(String why) { q.add("refused " + why); }
        @Override public void onHidden(String why) { q.add("hidden " + why); }
        @Override public void onFailed(QrDisplay.Failure f) { q.add("failed " + f); }

        String next() throws InterruptedException {
            return q.poll(5, TimeUnit.SECONDS);
        }
    }

    private static AdbQrTvLink link(FakeQrTv tv) {
        return new AdbQrTvLink(tv.host(), tv.port(), 1_000, 2_000, 60_000);
    }

    @Test public void showThenPhoneHides() throws Exception {
        try (FakeQrTv tv = FakeQrTv.start()) {
            AdbQrTvLink l = link(tv);
            Rec rec = new Rec();
            l.show("abcd1234efgh", "phone-1", "示例手机", QR.toCharArray(), Protocol.PAIR_QR_TTL_MS, rec);
            assertEquals("shown " + Protocol.PAIR_QR_TTL_MS, rec.next());
            PairQr.Show show = tv.lastShow();
            assertNotNull(show);
            assertEquals("abcd1234efgh", show.sid);
            assertEquals("phone-1", show.id);
            assertEquals("示例手机", show.name);
            assertEquals(QR, show.qr);
            assertEquals("abcd1234efgh", tv.currentSid());

            l.hide(Protocol.PAIR_QR_WHY_PAIRED);
            assertTrue(tv.awaitReceived(2, 3_000));
            PairQr.Hide hide = tv.lastHide();
            assertNotNull(hide);
            assertEquals("abcd1234efgh", hide.sid);
            assertEquals("phone-1", hide.id);
            assertEquals(Protocol.PAIR_QR_WHY_PAIRED, hide.why);
            assertNull("手机自己撤的，电视回的 hidden phone 不再回调", rec.q.poll(500, TimeUnit.MILLISECONDS));
        }
    }

    @Test public void tvLeavesPage() throws Exception {
        try (FakeQrTv tv = FakeQrTv.start()) {
            Rec rec = new Rec();
            link(tv).show("abcd1234efgh", "phone-1", "", QR.toCharArray(), Protocol.PAIR_QR_TTL_MS, rec);
            assertEquals("shown " + Protocol.PAIR_QR_TTL_MS, rec.next());
            tv.hideFromTv(Protocol.PAIR_QR_WHY_LEFT);
            assertEquals("hidden " + Protocol.PAIR_QR_WHY_LEFT, rec.next());
        }
    }

    @Test public void busyTvRefuses() throws Exception {
        try (FakeQrTv tv = FakeQrTv.start()) {
            tv.mode(FakeQrTv.Mode.REFUSE).refuse(Protocol.PAIR_QR_WHY_BUSY);
            Rec rec = new Rec();
            link(tv).show("abcd1234efgh", "phone-1", "", QR.toCharArray(), Protocol.PAIR_QR_TTL_MS, rec);
            assertEquals("refused " + Protocol.PAIR_QR_WHY_BUSY, rec.next());
        }
    }

    @Test public void anotherPhoneIsBusy() throws Exception {
        try (FakeQrTv tv = FakeQrTv.start()) {
            Rec a = new Rec();
            link(tv).show("abcd1234efgh", "phone-1", "", QR.toCharArray(), Protocol.PAIR_QR_TTL_MS, a);
            assertEquals("shown " + Protocol.PAIR_QR_TTL_MS, a.next());
            Rec b = new Rec();
            link(tv).show("zzzz1234efgh", "phone-2", "", QR.toCharArray(), Protocol.PAIR_QR_TTL_MS, b);
            assertEquals("refused " + Protocol.PAIR_QR_WHY_BUSY, b.next());
        }
    }

    @Test public void oldTvIsUnsupported() throws Exception {
        try (FakeQrTv tv = FakeQrTv.start()) {
            tv.mode(FakeQrTv.Mode.OLD_TV);
            Rec rec = new Rec();
            link(tv).show("abcd1234efgh", "phone-1", "", QR.toCharArray(), Protocol.PAIR_QR_TTL_MS, rec);
            assertEquals("failed " + QrDisplay.Failure.UNSUPPORTED, rec.next());
        }
    }
}
