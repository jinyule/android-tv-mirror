package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import com.jinyule.mirror.sender.vd.builtin.HelperRound.Phase;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

public class HelperPropertyTest {
    // cfc4d80f / fab4ae3d：乐观交接每轮最多一次，旧代次不能改变新一轮快照。
    @Test public void provisionalHandoffProperty() {
        Prop.forAll("handoff", 150, r -> {
            HelperRound round = new HelperRound();
            long time = r.nextInt(1000, 10000);
            int stale = round.begin(true, time);
            round.stop();
            long start = time + 1;
            int gen = round.begin(true, start, true);
            int attempts = r.nextInt(2, 4);
            for (int attempt = 0; attempt < attempts; attempt++) {
                assertFalse(round.to(stale, Phase.LAUNCHING));
                assertTrue(round.to(gen, Phase.LAUNCHING));
                assertTrue(round.to(gen, Phase.WAITING_HANDOFF));
                assertFalse(round.handoff(stale, time));
                time += r.nextInt(100, 1000);
                assertTrue(round.handoff(gen, time));
                assertEquals(attempt == 0, round.provisional(gen));
                HelperRound.View snapshot = round.view();
                assertEquals(start, snapshot.startedAt);
                assertEquals(gen, snapshot.generation);
                assertEquals(Phase.HOLDING, snapshot.phase);
                round.died(gen, ++time);
                assertFalse(round.provisional(gen));
                if (attempt + 1 == attempts) break;
                assertTrue(round.retryNow(gen));
            }
        });
    }

    // e69ac5e9 / 799fe387：多次绑定中，过晚发布不能让已经结束的租约复活。
    @Test public void bindingLeaseProperty() {
        class Lease {
            final AtomicLong sequence = new AtomicLong(Long.MIN_VALUE);
            CastLease<Long> lease = new CastLease<>();
            long last = -1;
            Long active;
            boolean ended;
            void apply(int event) {
                if (event == 0) {
                    assertEquals(active, lease.finish());
                    active = null;
                    ended = true;
                } else if (event == 1) {
                    lease = new CastLease<>();
                    ended = false;
                    active = null;
                } else {
                    long order = BindingOrder.next(sequence, event);
                    assertTrue(order > last && order >= event);
                    if (event > last) assertEquals(event, order);
                    last = order;
                    assertEquals(!ended, lease.publish(order));
                    if (!ended) active = order;
                }
                assertEquals(ended, lease.finished());
            }
        }
        Prop.stateMachine("lease", 200, 100, Lease::new, r -> r.nextInt(8), Lease::apply);
    }
}
