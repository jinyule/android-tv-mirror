package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class RenewHistoryPropertyTest {
    // 2edaac41 / c5b7403a. Model the main thread by draining one callback at a time.
    // Each start has a unique serial. Only the last uninterrupted start can report.
    @Test public void queuedCompletionsRespectStopAndReplacement() {
        Prop.forAll("renew queue", 300, random -> {
            JobRuns<Integer> runs = new JobRuns<>();
            ArrayDeque<Runnable> main = new ArrayDeque<>();
            List<JobRuns.Run<Integer>> handles = new ArrayList<>();
            List<Integer> ids = new ArrayList<>();
            List<Integer> waiting = new ArrayList<>();
            int[] owner = {-1, -1, -1};
            boolean[] outstanding = new boolean[120];
            int[] reports = new int[120];
            for (int step = 0; step < 120; step++) {
                int id = random.nextInt(owner.length);
                switch (random.nextInt(6)) {
                    case 0:
                    case 1:
                        owner[id] = handles.size();
                        waiting.add(handles.size());
                        ids.add(id);
                        handles.add(runs.start(id));
                        break;
                    case 2:
                        int old = owner[id];
                        Integer expected = old >= 0 && outstanding[old] ? old : null;
                        assertEquals(expected, runs.stop(id));
                        if (old >= 0) outstanding[old] = false;
                        owner[id] = -1;
                        break;
                    case 3:
                    case 4:
                        if (waiting.isEmpty()) break;
                        int serial = waiting.remove(random.nextInt(waiting.size()));
                        int job = ids.get(serial);
                        JobRuns.Run<Integer> run = handles.get(serial);
                        // Sometimes initialization failed before a ticket was issued.
                        if (random.nextInt(5) != 0) {
                            outstanding[serial] = owner[job] == serial;
                            assertEquals(outstanding[serial], runs.attach(run, serial));
                        }
                        runs.settle(run, main::add, result -> {
                            assertEquals(owner[job] == serial, result.reportFinished);
                            assertEquals(outstanding[serial] ? Integer.valueOf(serial) : null, result.ticket);
                            outstanding[serial] = false;
                            if (owner[job] == serial) owner[job] = -1;
                            reports[serial]++;
                        });
                        assertEquals(0, reports[serial]);
                        break;
                    default:
                        if (!main.isEmpty()) main.remove().run();
                }
                int live = 0;
                for (int serial : owner) if (serial >= 0) live++;
                assertEquals(live, runs.running());
            }
            while (!main.isEmpty()) main.remove().run();
            for (int i = 0; i < handles.size(); i++) {
                assertEquals(waiting.contains(i) ? 0 : 1, reports[i]);
                assertFalse(outstanding[i]);
            }
        });
    }
}
