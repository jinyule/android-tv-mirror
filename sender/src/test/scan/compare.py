"""Run from the repository root with JBR 25 on PATH. Writes only to the output directory."""
import argparse
import csv
import hashlib
from pathlib import Path
import random
import statistics as st
import subprocess as sp
import time


BASE = "f8ee4b41"
HERE = Path(__file__).resolve().parent
MAIN = Path("sender/src/main/java/com/jinyule/mirror/sender")
TEST = Path("sender/src/test/java/com/jinyule/mirror/sender")
PACKAGE = "com.jinyule.mirror.sender."
ZXING = next((Path.home() / ".gradle/caches/modules-2/files-2.1/com.google.zxing/core/3.5.4").glob("*/*.jar"))


def compile_probes(out):
    for tag in ("old", "new"):
        dst = out / tag
        dst.mkdir()
        for src in (MAIN / "QrFrameDecoder.java", MAIN / "ScanZoom.java", TEST / "ScanRangeSim.java"):
            data = sp.check_output(["git", "show", f"{BASE}:{src}"]) if tag == "old" else src.read_bytes()
            (dst / src.name).write_bytes(data)
        # Exact ScanBench prefix through the first decode. Only skip the subsequent measurements.
        bench = (TEST / "ScanBench.java").read_text()
        marker = '        measure("center cold",'
        assert bench.count(marker) == 1
        (dst / "ScanBench.java").write_text(bench.replace(marker, '        if (args.length == 0) return;\n' + marker))
        sp.run(["javac", "-cp", ZXING, "-d", dst, *sorted(dst.glob("*.java")), HERE / "ScanCold.java"], check=True)
        sp.run(java(dst, "ScanCold", "frame", dst / "frame"), check=True)
    y = (out / "old/frame").read_bytes()
    assert y == (out / "new/frame").read_bytes() and len(y) == 1920 * 1440
    print("4m seed 42 frame sha256", hashlib.sha256(y).hexdigest(), flush=True)
    (out / "square").write_bytes(b"".join(y[i + 240:i + 1680] for i in range(0, len(y), 1920)))


def java(dst, probe, *args):
    return ["java", "-Xmx512m", "-cp", f"{dst}:{ZXING}", PACKAGE + probe, *args]


def sample(out, tag, mode):
    if mode == "pipeline":
        lines = sp.check_output(java(out / tag, "ScanBench"), text=True).splitlines()
        assert len(lines) == 2 and lines[1].startswith("whole cold ")
        return dict(render=float(lines[0].split()[2][:-2]), whole=float(lines[1].split()[2][:-2]),
                    whole_B=int(lines[1].split()[3][:-1]))
    path = out / ("square" if mode == "square" else "old/frame")
    start = time.perf_counter_ns()
    with sp.Popen(java(out / tag, "ScanCold", mode, path), stdout=sp.PIPE, text=True) as proc:
        line = proc.stdout.readline()
        main = time.perf_counter_ns()
        assert line.strip() == "main"
        values = list(map(int, proc.stdout.read().split()))
        assert proc.wait() == 0
    names = ["class", "construct", "whole", "init_decode", "init_B", "whole_B"]
    if mode == "hot":
        names += ["hot_whole", "hot_center", "hot_whole_B", "hot_center_B"]
    assert len(values) == len(names)
    row = {name: value if name.endswith("_B") else value / 1e6 for name, value in zip(names, values)}
    row["startup"] = (main - start) / 1e6
    return row


def summarize(rows):
    rng = random.Random(42)
    print("metric (ms or B)  old median/p95/sd  new median/p95/sd  paired delta median [bootstrap 95% CI]")
    for col in rows[0]["old"]:
        a, b = ([r[tag][col] for r in rows] for tag in ("old", "new"))
        diff = [y - x for x, y in zip(a, b)]
        boot = sorted(st.median(rng.choices(diff, k=len(diff))) for _ in range(5000))
        def desc(v):
            return f"{st.median(v):.4f}/{st.quantiles(v, n=100, method='inclusive')[94]:.4f}/{st.stdev(v):.4f}"
        print(f"{col}  {desc(a)}  {desc(b)}  {st.median(diff):.4f} [{boot[125]:.4f}, {boot[4874]:.4f}]")
    print(flush=True)


def run_pairs(out, mode, count):
    print(mode, count, "pairs", flush=True)
    rows = []
    with (out / (mode + ".csv")).open("w") as f:
        for i in range(count):
            pair = {}
            for tag in (("old", "new") if i % 2 == 0 else ("new", "old")):
                pair[tag] = sample(out, tag, mode)
                if not rows and len(pair) == 1:
                    writer = csv.writer(f)
                    writer.writerow(["pair", "tag", *pair[tag]])
                writer.writerow([i, tag, *pair[tag].values()])
                f.flush()
            rows.append(pair)
    summarize(rows)


def verify(out):
    dst = out / "new"
    for name in ("ScanRangeSim", "QrFrameDecoder"):
        ref = {"ScanRangeSim": "ReferenceSim", "QrFrameDecoder": "ReferenceDecoder"}[name]
        src = (out / "old" / (name + ".java")).read_text()
        (out / (ref + ".java")).write_text(src.replace(name, ref))
    sp.run(["javac", "-cp", f"{dst}:{ZXING}", "-d", dst, *sorted(out.glob("Reference*.java")),
            HERE / "ScanTrace.java"], check=True)
    with (out / "trace.log").open("w") as log:
        sp.run(java(dst, "ScanTrace"), stdout=log, check=True)
    for tag in ("old", "new"):
        with (out / f"{tag}.log").open("w") as log:
            sp.run(java(out / tag, "ScanBench", out / tag), stdout=log, check=True)
    for i in range(6):
        assert (out / f"old/frame-{i}").read_bytes() == (out / f"new/frame-{i}").read_bytes()
    before, after = [(out / f"{tag}.log").read_text().splitlines()[5:] for tag in ("old", "new")]
    assert len(before) == 30 and before == after
    trace = (out / "trace.log").read_text().splitlines()
    assert trace[:-1] == before[6:]
    print("Matched 6 edge/noise frames, 24 trials,", trace[-1])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    parser.add_argument("--pairs", type=int, default=80)
    parser.add_argument("--hot-pairs", type=int, default=24)
    args = parser.parse_args()
    args.out.mkdir(parents=True)
    sp.run(["java", "-version"], check=True)
    compile_probes(args.out)
    for mode in ("fixed", "pipeline", "square", "hot"):
        run_pairs(args.out, mode, args.hot_pairs if mode == "hot" else args.pairs)
    verify(args.out)
