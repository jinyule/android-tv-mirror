"""Compare this Java common tree to pinned Swift protocol sources on macOS.
Only reads Git objects. Isolate the two frame routines from their platform dependencies.
"""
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
    return subprocess.check_output(["git", "show", f"{rev}:{path}"], cwd=ROOT, text=True)


def build(tmp):
    for name in ("Proto", "Message", "ClockSync", "KeyValues"):
        path = f"MirrorKit/Proto/{name}.swift"
        (tmp / f"{name}.swift").write_text(source("7a3bc446", f"{IOS}/{path}"))
    swift = source("7a3bc446", f"{IOS}/MirrorMedia/FrameClock.swift")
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

    java = source("35a0763c", f"sender/src/main/{JAVA}/sender/FramePacer.java")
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
    for count, tail in itertools.product((0, 1, 2, 3, 1024, 65536), ("", "\n")):
        raw = ("bad\n=x\nk=old\r\nn=😀\nk=客\r厅=2" + "\r" * count + tail).encode()
        yield "K " + base64.b64encode(raw).decode()
    for fps in (24, 30, 60, 120):
        for delta in (-200000001, -200000000, 100000000, 100000001, 200000000, 200000001):
            yield f"F 1000000000 {1000000000 + delta} {fps}"
        for src in (LO, 0, 1, HI):
            yield f"F 1000000000 {src} {fps}"
    # Synthetic endpoint: the first frame is exactly on Android's acceptance boundary.
    yield f"F {HI - 100000000} {HI} 60"


def run():
    lines = list(vectors())
    inputs = "\n".join(lines) + "\n"
    cases = [v for v in lines if v != "R"]
    with tempfile.TemporaryDirectory() as directory:
        tmp = Path(directory)
        build(tmp)
        outputs = [subprocess.check_output(cmd, cwd=tmp, text=True, input=inputs).splitlines()
                   for cmd in (["java", "Compare"], ["./swift-check"])]
    if any(len(out) != len(cases) for out in outputs):
        raise AssertionError("missing output")
    clocks = kv = frames = 0
    endpoint = False
    for case, java, swift in zip(cases, *outputs):
        if case.startswith("F "):
            frames += 1
            now, src, fps = map(int, case.split()[1:])
            interval = 10**9 // fps
            gap = interval - min(2000000, interval // 12)
            if now == HI - 100000000:
                if java != f"{HI} {now + interval}" or swift != f"{HI} {HI}":
                    raise AssertionError(f"Review endpoint behavior: Java={java}, Swift={swift}")
                endpoint = True
                continue
            for platform, result, keep in (("Android", java, src - now <= 100000000),
                                           ("Swift", swift, abs(src - now) <= 200000000)):
                first = src if keep and src > 0 else now
                if result != f"{first} {max(now + interval, first + gap)}":
                    raise AssertionError(f"{platform} {case}: {result}")
        elif java != swift:
            raise AssertionError(f"{case[:100]}: Java={java[:100]}, Swift={swift[:100]}")
        elif case.startswith("K "):
            kv += 1
        else:
            clocks += 1
    print(f"Matched ClockSync={clocks}, KV={kv}. Two-frame checks={frames} per port "
          f"(includes expected Android near-MAX regression={endpoint}).")


if __name__ == "__main__":
    run()
