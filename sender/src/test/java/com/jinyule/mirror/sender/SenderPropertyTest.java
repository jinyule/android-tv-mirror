package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.VdStateMachine;
import com.jinyule.mirror.sender.vd.VdStateMachine.Event;
import com.jinyule.mirror.sender.vd.VdStateMachine.State;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.Test;

public class SenderPropertyTest {
    // 80802132 / af35455a：有编号时，列表跟着电视走，在线探测则必须同时对上地址。
    @Test public void addressPermutationProperty() {
        Prop.forAll("tv identity", 200, r -> {
            List<DeviceHistory.Entry> history = new ArrayList<>();
            List<DeviceDiscovery.Found> replies = new ArrayList<>();
            int n = r.nextInt(2, 8);
            int shift = r.nextInt(n);
            for (int i = 0; i < n; i++) {
                history.add(new DeviceHistory.Entry("TV" + i, "10.0.0." + (i + 1), 27183, "id" + i));
                String host = "10.0.0." + ((i + shift) % n + 1);
                replies.add(r.nextInt(i + 1), new DeviceDiscovery.Found("new" + i, host, 27183, "id" + i));
            }
            List<TvList.Item> list = TvList.merge(history, replies);
            assertEquals(n, list.size());
            for (int i = 0; i < n; i++) {
                TvList.Item item = list.get(i);
                assertTrue(item.inHistory && item.found);
                assertEquals("id" + i, item.key());
                assertEquals("new" + i, item.target.name);
                assertEquals(history.get((i + shift) % n).host, item.target.host);
                assertEquals(shift == 0, TvPresence.answered(history.get(i), replies, list));
            }
        });
    }

    // 9164a39f：三轮未答才敲端口，换网络清掉上次敲通的冷却。
    @Test public void absenceProperty() {
        class Model {
            final TvAbsence tv = new TvAbsence();
            long now, cooldown;
            int missed;
            boolean gone;
            void step(int event) {
                now += 2000;
                switch (event) {
                    case 0:
                        tv.newNetwork();
                        cooldown = 0;
                        missed = 0;
                        gone = false;
                        break;
                    case 1:
                        tv.open("A", now);
                        cooldown = now + 30000;
                        missed = 0;
                        gone = false;
                        break;
                    case 2:
                        tv.clear("A");
                        missed = 0;
                        gone = false;
                        break;
                    default:
                        boolean knock = ++missed >= 3 && now >= cooldown && !gone;
                        assertEquals(knock, tv.missed("A", false, now));
                        if (knock && event == 3) {
                            tv.gone("A");
                            gone = true;
                        }
                }
                assertEquals(gone, tv.gone().contains("A"));
                assertEquals(missed > 0 && missed < 3 && now >= cooldown, tv.askAgain("A", now));
                assertFalse(tv.askAgain("B", now));
            }
        }
        Prop.stateMachine("absence", 200, 120, Model::new, r -> r.nextInt(9), Model::step);
    }

    // 36edc529
    @Test public void canonicalAddressProperty() {
        Prop.forAll("IPv4", 300, r -> {
            int a = r.nextInt(256), b = r.nextInt(256), c = r.nextInt(256), d = r.nextInt(256);
            int port = r.nextInt(1, 65535);
            String input = String.format(Locale.ROOT, "%03d。%03d。%03d。%03d：%d", a, b, c, d, port);
            AddressParser.Result parsed = AddressParser.parse(input);
            assertTrue(parsed.ok());
            assertEquals(a + "." + b + "." + c + "." + d, parsed.host);
            assertEquals(port, parsed.port);
            assertTrue(AddressParser.isIpv4Literal(parsed.host));
            assertFalse(AddressParser.parse(parsed.host + ":" + r.nextInt(65536, 99999)).ok());
            assertFalse(AddressParser.parse("10.0.0." + r.nextInt(256, 999)).ok());
        });
    }

    // 3af106fa：队列都有数据时两种配额任一用完都要让出一帧。
    @Test public void audioFairnessProperty() {
        Prop.forAll("audio fairness", 200, r -> {
            MediaScheduler scheduler = new MediaScheduler();
            long now = 0;
            for (int burst = 0; burst < 20; burst++) {
                long start = now, bytes = 0;
                while (bytes < 65536 && now - start < 100000) {
                    assertTrue(scheduler.pickAudio(true, true, now));
                    int n = r.nextInt(512, 16384);
                    scheduler.onAudioTaken(n);
                    bytes += n;
                    now += r.nextInt(0, 24000);
                }
                assertFalse(scheduler.pickAudio(true, true, now));
            }
        });
    }

    // 581088cf / 37c886a7：从原始样本独立重算两个滑窗，重复重置不能缩短预热期。
    @Test public void slowNetworkProperty() {
        Prop.forAll("slow net", 200, r -> {
            SlowNetJudge judge = new SlowNetJudge();
            List<Integer> samples = new ArrayList<>();
            long quiet = 0;
            for (long now = 0; now < 150000; now += 1000) {
                if (r.nextInt(20) == 0) {
                    int delay = r.nextBoolean() ? 8000 : 15000;
                    judge.reset(now, delay);
                    samples.clear();
                    quiet = Math.max(quiet, now + delay);
                }
                int v = r.nextInt(3);
                judge.tick(now, v == 0 ? SlowNetJudgeTest.GOOD : v == 1 ? SlowNetJudgeTest.MILD : SlowNetJudgeTest.BAD);
                if (now >= quiet) samples.add(v);
                int bad = 0, heavy = 0;
                for (int j = 1; j <= Math.min(12, samples.size()); j++) {
                    int s = samples.get(samples.size() - j);
                    if (s > 0) bad++;
                    if (j <= 8 && s == 2) heavy++;
                }
                assertEquals(now >= quiet, judge.judging(now));
                assertEquals(bad >= 9 || heavy >= 6, judge.slow());
            }
        });
    }

    // 9a1bc46f / eca912db：旋转先到时按自然方向补齐；黑边不传触摸。
    @Test public void rotationAndTouchProperty() {
        Prop.forAll("display touch", 200, r -> {
            int w = r.nextInt(320, 1440), h = r.nextInt(w + 1, 3840);
            DisplayGeometry g = new DisplayGeometry();
            g.update(w, h, 0, 1);
            int angle = r.nextBoolean() ? 90 : 270;
            assertTrue(g.update(w, h, angle, 101));
            assertTrue(g.needsRecheck());
            assertEquals(h, g.width());
            assertEquals(w, g.height());
            assertFalse(g.update(h, w, angle, 401));
            assertFalse(g.needsRecheck());
            TouchMapper mapper = new TouchMapper(w, h, h, w);
            float u = (float) r.nextDouble(), v = (float) r.nextDouble();
            float[] mapped = mapper.map(mapper.left + u * mapper.rectW, mapper.top + v * mapper.rectH);
            assertEquals(Math.min(h - 1, u * h), mapped[0], 0.01);
            assertEquals(Math.min(w - 1, v * w), mapped[1], 0.01);
            assertNull(mapper.map(w / 2f, mapper.top - 1));
            assertArrayEquals(new float[] {h - 1, w - 1}, mapper.map(w, mapper.top + mapper.rectH), 0);
        });
    }

    @Test public void displayLifecycleProperty() {
        Prop.stateMachine("vd close", 200, 100, VdStateMachine::new, r -> r.pick(Event.values()), (vd, event) -> {
            State before = vd.state();
            boolean accepted = vd.on(event);
            if (!accepted) assertEquals(before, vd.state());
            if (before == State.CLOSED) assertFalse(accepted);
            if (event == Event.CLOSE) assertEquals(State.CLOSED, vd.state());
            if (before != State.CLOSED && (event == Event.SERVICE_DIED || event == Event.FAILURE)) {
                assertEquals(State.FAILED, vd.state());
                assertFalse(vd.serviceUsable());
                assertNotNull(vd.lastError());
            }
            if (vd.hasDisplay()) {
                assertTrue(vd.serviceUsable());
                assertTrue(vd.state() == State.RUNNING || vd.state() == State.DISPLAY);
            }
            if (accepted && event == Event.APP_STARTED) {
                assertTrue(before == State.DISPLAY || before == State.RUNNING);
                assertEquals(State.RUNNING, vd.state());
            }
        });
    }

    // de57d04c
    @Test public void zoomDwellProperty() {
        Prop.forAll("zoom dwell", 200, r -> {
            ScanZoom zoom = new ScanZoom(10);
            QrFrameDecoder.Outcome code = new QrFrameDecoder.Outcome();
            code.finders = 2;
            code.modulePx = 1 + (float) r.nextDouble();
            code.cx = r.nextInt(1440);
            code.cy = r.nextInt(1440);
            int start = r.nextInt(10000), dt = r.nextInt(25, 250);
            for (int elapsed = 0; elapsed < 1100; elapsed += dt) {
                zoom.onFrame(code, 1440, 1440, zoom.crop(), start + elapsed);
                assertEquals(elapsed >= 500, zoom.auto());
                assertEquals(elapsed >= 500 ? 2f : 1f, zoom.zoom(), 0);
                float[] rect = zoom.crop();
                assertTrue(rect[0] >= 0 && rect[1] >= 0 && rect[2] <= 1 && rect[3] <= 1);
            }
            assertTrue(zoom.onFrame(new QrFrameDecoder.Outcome(), 1440, 1440, zoom.crop(), start + 6200));
            assertFalse(zoom.auto());
            assertEquals(1, zoom.zoom(), 0);
        });
    }
}
