package com.jinyule.mirror.sender.vd;

/** In-memory symbolic slot values only. Never access PrefsStore. */
public final class SlotChecks implements VdHelperNonces.Store {
    private VdHelperNonces.Slots slots = new VdHelperNonces.Slots("old", null, 0);
    public VdHelperNonces.Slots load() { return slots; }
    public void save(VdHelperNonces.Slots value) { slots = value; }

    public static void main(String[] args) {
        int cases = 0;
        for (long age : new long[]{-1, 0, 29999, 30000, 30001}) {
            for (String offer : new String[]{"old", "issued", "unknown", null}) {
                SlotChecks store = new SlotChecks();
                long[] now = {100};
                int[] n = {0};
                VdHelperNonces slots = new VdHelperNonces(store, () -> now[0],
                        () -> n[0]++ == 0 ? "issued" : "next");
                slots.issueLaunch();
                now[0] += age;
                boolean expected = "old".equals(offer) || ("issued".equals(offer) && age >= 0 && age <= 30000);
                VdHelperNonces.Slots before = store.load();
                boolean matches = slots.matches(offer);
                String result = slots.accept(offer);
                if (matches != expected || (expected ? !"next".equals(result) : result != null)
                        || (!expected && before != store.load())
                        || (expected && (!slots.matches("next") || slots.accept("old") != null
                            || slots.accept("issued") != null || store.slots.launch != null))) {
                    throw new AssertionError("slot case " + cases);
                }
                cases++;
            }
        }
        System.out.println("V3 VdHelperNonces: in-memory TTL/rotation cases=" + cases);
    }
}
