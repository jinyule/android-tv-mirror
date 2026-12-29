"""Compare Java and Swift from the current source tree on macOS (no Git required).
Explicit --ios-ref and --android-ref read Git objects for those ports only.
The Java common sources always come from this tree.
"""
import argparse
import base64
import itertools
from pathlib import Path
import random
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[2]
IOS = "ios/JingtouKit/Sources"
JAVA = "java/com/jinyule/mirror"
LO, HI = -(1 << 63), (1 << 63) - 1


def source(rev, path):
    if rev is None:
        return (ROOT / path).read_text(encoding="utf-8")
    return subprocess.check_output(["git", "show", f"{rev}:{path}"], cwd=ROOT, encoding="utf-8")


def resolve(ref):
    if ref is None:
        return None
    return subprocess.check_output(["git", "rev-parse", "--verify", "--end-of-options", ref + "^{commit}"],
                                   cwd=ROOT, text=True).strip()


def build(tmp, ios, android):
    for name in ("Proto", "Message", "ClockSync", "KeyValues"):
        path = f"MirrorKit/Proto/{name}.swift"
        (tmp / f"{name}.swift").write_text(source(ios, f"{IOS}/{path}"), encoding="utf-8")
    swift = source(ios, f"{IOS}/MirrorMedia/FrameClock.swift")
    (tmp / "FrameClock.swift").write_text(swift[:swift.index("\n}", swift.index("struct FrameClock")) + 2])
    (tmp / "main.swift").write_text("""
import Foundation
var cs = ClockSync()
while let line = readLine() {
    let f = line.split(separator: " ")
    switch f[0] {
    case "R": cs = ClockSync()
    case "K": print(KeyValues.decode(Data(base64Encoded: String(f[1]))!).encode().base64EncodedString())
    case "F":
        let now = Int64(f[1])!, src = Int64(f[2])!, fps = Int(f[3])!
        var clock = FrameClock()
        clock.configure(fps: fps, nowNs: now)
        clock.arrived(now)
        let first = clock.drawn(now, sourcePtsNs: src)
        let next = now + clock.intervalNs
        clock.arrived(next)
        print(first, clock.drawn(next, sourcePtsNs: next))
    default:
        let t = f.map { Int64($0)! }
        let r = cs.addSample(t[0], t[1], t[2], t[3])
        print(r, cs.bestRttUs, cs.offsetUs, cs.localToRemote(t[4]), cs.remoteToLocal(t[4]))
    }
}
""")
    subprocess.run(["swiftc", *sorted(tmp.glob("*.swift")), "-o", "swift-check"], cwd=tmp, check=True)

    java = source(android, f"sender/src/main/{JAVA}/sender/FramePacer.java")
    if "    static long presentationNs(" not in java:
        raise RuntimeError("FramePacer.presentationNs is missing from the selected Android source. "
                           "Use an integrated tree or supply --android-ref.")
    method = java.index("    static long presentationNs(")
    (tmp / "Compare.java").write_text("""
import com.jinyule.mirror.proto.*;
import java.io.*;
import java.util.Base64;
class Compare {
""" + java[method:java.index("\n    }", method) + 6] + """
    public static void main(String[] args) throws Exception {
        ClockSync cs = new ClockSync();
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = reader.readLine()) != null) {
            String[] f = line.split(" ");
            if (f[0].equals("R")) cs.reset();
            else if (f[0].equals("K")) {
                byte[] b = Base64.getDecoder().decode(f[1]);
                System.out.println(Base64.getEncoder().encodeToString(KeyValues.decode(b).encode()));
            } else if (f[0].equals("F")) {
                long now = Long.parseLong(f[1]), src = Long.parseLong(f[2]);
                long interval = 1000000000L / Integer.parseInt(f[3]);
                long gap = interval - Math.min(2000000L, interval / 12);
                long first = presentationNs(src, now, 0, gap);
                long next = now + interval;
                System.out.println(first + " " + presentationNs(next, next, first, gap));
            } else {
                long[] t = java.util.Arrays.stream(f).mapToLong(Long::parseLong).toArray();
                long r = cs.addSample(t[0], t[1], t[2], t[3]);
                System.out.println(r + " " + cs.bestRttUs() + " " + cs.offsetUs() + " "
                        + cs.localToRemote(t[4]) + " " + cs.remoteToLocal(t[4]));
            }
        }
    }
}
""")
    proto = ROOT / f"common/src/main/{JAVA}/proto"
    subprocess.run(["javac", "-encoding", "UTF-8", "-d", tmp, *sorted(proto.glob("*.java")), "Compare.java"],
                   cwd=tmp, check=True)


def kv_cases():
    # A shared bug would pass a Java-vs-Swift comparison. Check the wire bytes
    # independently, including the original protocol's single trailing CR rule.
    yield "b=值=2\r\r\n", "b=值=2\r\n"
    for count, tail in itertools.product((0, 1, 2, 3, 1024, 65536), ("", "\n")):
        raw = "bad\n=x\nk=old\r\nn=😀\nk=客\r厅=2" + "\r" * count + tail
        expected = "k=客\r厅=2" + "\r" * max(0, count - 1) + "\nn=😀\n"
        yield raw, expected


def vectors():
    edges = (LO, LO + 1, -1, 0, 1, HI // 3, HI // 3 + 1, HI - 1, HI)
    for a, b, c, d in itertools.product(edges, repeat=4):
        yield "R"
        yield f"{a} {b} {c} {d} {c}"
    rng = random.Random(42)
    for best in (0, 5000, HI // 3, HI // 3 + 1, HI - 1):
        yield "R"
        yield f"0 0 0 {best} 0"
        # Ties after wrap, repeated outliers, invalid samples between rejections.
        for n in range(200):
            if n % 3 == 0:
                yield f"{HI} 0 0 {LO} 0"
            rtt = rng.choice((0, 7, 10000, 10001, HI, HI - 1))
            remote = rng.randrange(-1000, 1001)
            yield f"0 {remote} {remote} {rtt} {rng.choice(edges)}"
    for fps in (24, 30, 60, 120):
        for delta in (-200000001, -200000000, 100000000, 100000001, 150000000, 200000000, 200000001):
            yield f"F 1000000000 {1000000000 + delta} {fps}"
        for src in (LO, 0, 1, HI):
            yield f"F 1000000000 {src} {fps}"
        # Includes the original 60fps counterexample and both sides of the
        # last+gap overflow threshold. The second draw time itself always fits.
        interval = 10**9 // fps
        gap = interval - min(2000000, interval // 12)
        for room in (0, 1, gap - 1, gap, gap + 1):
            yield f"F {HI - 100000000} {HI - room} {fps}"


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ios-ref", help="Git revision for Swift protocol and FrameClock sources")
    parser.add_argument("--android-ref", help="Git revision for Android FramePacer only")
    args = parser.parse_args()
    ios, android = resolve(args.ios_ref), resolve(args.android_ref)
    print(f"Java common=tree, Swift={ios or 'tree'}, Android FramePacer={android or 'tree'}", flush=True)
    expected_kv = {"K " + base64.b64encode(raw.encode()).decode(): expected.encode()
                   for raw, expected in kv_cases()}
    lines = [*expected_kv, *vectors()]
    inputs = "\n".join(lines) + "\n"
    cases = [v for v in lines if v != "R"]
    with tempfile.TemporaryDirectory() as directory:
        tmp = Path(directory)
        build(tmp, ios, android)
        outputs = [subprocess.check_output(cmd, cwd=tmp, text=True, input=inputs).splitlines()
                   for cmd in (["java", "Compare"], ["./swift-check"])]
    if any(len(out) != len(cases) for out in outputs):
        raise AssertionError("missing output")
    clocks = kv = frames = endpoints = 0
    for case, java, swift in zip(cases, *outputs):
        if case.startswith("F "):
            frames += 1
            now, src, fps = map(int, case.split()[1:])
            interval = 10**9 // fps
            gap = interval - min(2000000, interval // 12)
            if now == HI - 100000000:
                endpoints += 1
            for platform, result, keep in (("Android", java, src - now <= 100000000),
                                           ("Swift", swift, abs(src - now) <= 200000000)):
                first = src if keep and src > 0 else now
                second = max(now + interval, min(HI, first + gap))
                if result != f"{first} {second}":
                    raise AssertionError(f"{platform} {case}: {result}, expected {first} {second}")
        elif case.startswith("K "):
            kv += 1
            for platform, result in (("Java", java), ("Swift", swift)):
                if base64.b64decode(result, validate=True) != expected_kv[case]:
                    raise AssertionError(f"{platform} KV case {kv}: expected one trailing CR removed per line")
        elif java != swift:
            raise AssertionError(f"{case[:100]}: Java={java[:100]}, Swift={swift[:100]}")
        else:
            clocks += 1
    print(f"Matched ClockSync={clocks}, KV={kv}. Two-frame checks={frames} per port "
          f"(including {endpoints} near-MAX cases).")


if __name__ == "__main__":
    run()
