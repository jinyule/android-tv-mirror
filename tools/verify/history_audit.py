"""Check the frozen ledger, locate its evidence and optionally replay the new tests."""
import argparse
import csv
import os
import re
import subprocess
import tempfile
from collections import Counter, defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LEDGER = Path(__file__).with_name("history-audit.tsv")
TIP = "f8ee4b41c2a848fcf01d67c3c2861e760dd103d1"
KINDS = ("R", "F", "D", "T", "B", "U", "M", "M+")
JAVA = re.compile(r"@Test(?:\([^)]*\))?\s+public\s+void\s+(\w+)\s*\(")
SWIFT = re.compile(r"\bfunc\s+(test\w+)\s*\(")


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).splitlines()


def check(condition, message):
    if not condition:
        raise SystemExit(message)


def history():
    parents = {sha: ps for sha, *ps in (line.split() for line in git("rev-list", "--parents", TIP))}
    check(len(parents) == 653, "Expected all 653 commits. Check for shallow history or replacements.")
    # Compare against Git's automatic remerge, not just the first parent.
    deltas = defaultdict(list)
    sha = None
    for line in git("log", "--merges", "--remerge-diff", "--format=@@%H", "--name-only", TIP):
        if line.startswith("@@"):
            sha = line[2:]
        elif line:
            deltas[sha].append(line)
    return parents, deltas


def test_index():
    paths = {}
    for name in git("ls-files", "--cached", "--others", "--exclude-standard", "--",
                    "*Test.java", "*Tests.swift"):
        if "/test/" not in name and "/Tests/" not in name:
            continue
        key = name.split("/")[0] + "/" + Path(name).name
        check(key not in paths, "Ambiguous test file " + key)
        paths[key] = name
    return paths


def locate(ref, paths, cache):
    level, sep, target = ref.partition("=")
    key, _, method = target.partition("#")
    check(sep and level in ("P", "E") and key in paths, "Unknown evidence " + ref)
    path = paths[key]
    if path not in cache:
        source = (ROOT / path).read_text(encoding="utf-8")
        matches = list((JAVA if path.endswith(".java") else SWIFT).finditer(source))
        methods = {}
        for i, match in enumerate(matches):
            end = matches[i + 1].start() if i + 1 < len(matches) else len(source)
            body = source[match.end():end]
            methods[match[1]] = (1 + source.count("\n", 0, match.start()), body)
        cache[path] = methods
    check(method in cache[path], "Missing test " + ref)
    line, body = cache[path][method]
    if level == "P":
        check(re.search(r"\b(?:forAll|stateMachine)\s*\(", body), "Check property driver " + ref)
    return f"{path}:{line}#{method}"


def audit(show, groups):
    parents, deltas = history()
    paths, cache = test_index(), {}
    seen, kinds, unique = set(), Counter(), set()
    by_level, by_method = Counter(), defaultdict(list)
    selected = []
    with LEDGER.open(encoding="utf-8", newline="") as stream:
        rows = csv.reader(stream, delimiter="\t")
        check(next(rows) == ["sha", "kind", "behavior", "evidence"], "Bad header")
        for sha, kind, behavior, evidence in rows:
            check(sha in parents and sha not in seen, "Unknown or duplicate SHA " + sha)
            seen.add(sha)
            merge = len(parents[sha]) > 1
            check(kind in KINDS and bool(behavior.strip()), "Missing classification " + sha)
            check((kind.startswith("M") == merge) and ((kind == "M+") == (sha in deltas)),
                  "Recheck merge delta " + sha)
            kinds[kind] += 1
            refs = evidence.split()
            check(refs and len(set(refs)) == len(refs), "Missing or duplicate evidence " + sha)
            check((kind == "U") == (refs == ["?"]), "Recheck uncertainty " + sha)
            check(kind not in ("R", "F") or evidence != "-", "Missing disposition " + sha)
            locations = []
            for ref in refs:
                if ref in ("G", "D", "-", "?"):
                    check(ref in ("G", "D") or len(refs) == 1, "Mixed evidence " + sha)
                    continue
                location = locate(ref, paths, cache)
                locations.append(location)
                unique.add(ref)
                by_method[ref].append(sha[:8])
            if kind == "R":
                # Disjoint index of evidence pointers. Never a count of covered bugs.
                by_level[next(tag for tag in ("P", "E", "D", "G")
                              if any(ref[0] == tag for ref in refs))] += 1
            if show and sha.startswith(show):
                selected.append((sha, kind, behavior, evidence, locations))
    check(seen == set(parents), f"Missing SHA(s) {sorted(set(parents) - seen)}")
    print(len(seen), " ".join(f"{k}={kinds[k]}" for k in KINDS))
    print("R rows by first available level:", dict(by_level))
    print("Distinct test methods:", dict(Counter(ref[0] for ref in unique)))
    if groups:
        for ref, shas in sorted(by_method.items()):
            print(ref, *shas)
    if show:
        check(len(selected) == 1, "Specify a unique SHA prefix")
        sha, kind, behavior, evidence, locations = selected[0]
        print(sha, kind, behavior, evidence)
        print("parents", *parents[sha])
        changed = deltas[sha] if kind.startswith("M") else git(
            "diff-tree", "--root", "--no-commit-id", "--name-only", "-r", sha)
        for name in changed:
            print("delta", name)
        for location in locations:
            print("test", location)


# Original production sources, with only the *test imports* adapted to the old package.
# A compile error or an unrelated test failure must not count as a reproduction.
BEFORE = [
    ("d5b0ec0d", 653, "sender/Congestion", ["sender/CongestionController", "proto/Protocol"],
     "low_latency intervalUs=400001 growthMs=151"),
    ("8b950b52", 7859400125057528511, "receiver/Waiting",
     ["receiver/WaitingAwake", "receiver/PlayerKeys", "receiver/TvTokens"],
     "expected:<HOME_PASS> but was:<PASS>"),
    ("0c34ed98", 5871781006564002453, "sender/vd/StartWatch", ["sender/vd/ShizukuStartWatch"],
     "expected:<0> but was:<1>"),
]


def reproduce(android, libs, prop):
    for revision, seed, name, classes, reason in BEFORE:
        with tempfile.TemporaryDirectory() as tmp:
            for cls in classes:
                module = "common" if cls.startswith("proto/") else cls.split("/")[0]
                path = f"{module}/src/main/java/com/local/mirror/{cls}.java"
                data = subprocess.check_output(["git", "show", revision + "^:" + path], cwd=ROOT)
                (Path(tmp) / (Path(cls).name + ".java")).write_bytes(data)
            module = name.split("/")[0]
            test = name + "HistoryPropertyTest"
            path = ROOT / module / "src/test/java/com/jinyule/mirror" / (test + ".java")
            code = path.read_text(encoding="utf-8").replace("com.jinyule.mirror.", "com.local.mirror.")
            code = code.replace("com.local.mirror.proto.testing.Prop", "com.jinyule.mirror.proto.testing.Prop")
            (Path(tmp) / path.name).write_text(code, encoding="utf-8")
            subprocess.run(["javac", "-encoding", "UTF-8", "-proc:none", "-cp",
                            os.pathsep.join([android, *libs]), "-d", tmp, prop, *Path(tmp).glob("*.java")],
                           check=True)
            result = subprocess.run(["java", f"-Dprop.seed={seed}", "-cp", os.pathsep.join([tmp, *libs]),
                                     "org.junit.runner.JUnitCore", "com.local.mirror." + test.replace("/", ".")],
                                    capture_output=True, text=True)
            check(result.returncode == 1 and "Caused by: java.lang.AssertionError: " + reason in result.stdout,
                  f"Unexpected result on {revision}^\n" + result.stdout + result.stderr)
            print(f"Reproduced {revision}^ seed={seed} {reason}")


def replay(before):
    # A fresh JVM per seed. No Gradle task inputs, Android runtime, devices or network.
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
               or Path.home() / "Library/Android/sdk")

    def jar(variable, pattern):
        override = os.environ.get(variable)
        matches = [Path(override)] if override else list(cache.glob(pattern))
        check(len(matches) == 1 and matches[0].is_file(), "Set " + variable + " to the local jar path")
        return str(matches[0])

    android = os.environ.get("ANDROID_JAR", str(sdk / "platforms/android-36/android.jar"))
    check(Path(android).is_file(), "Set ANDROID_JAR to a local SDK android.jar")
    libs = [jar("JUNIT_JAR", "junit/junit/4.13.2/*/junit-4.13.2.jar"),
            jar("HAMCREST_JAR", "org.hamcrest/hamcrest-core/1.3/*/hamcrest-core-1.3.jar")]
    sources = [ROOT / "common/src/testFixtures/java/com/jinyule/mirror/proto/testing/Prop.java",
               ROOT / "common/src/main/java/com/jinyule/mirror/proto/Protocol.java"]
    tests = []
    for module, classes, properties in (
        ("sender", ["vd/ShizukuStartWatch", "vd/builtin/JobRuns", "CongestionController"],
         ["vd/StartWatch", "vd/builtin/Renew", "Congestion"]),
        ("receiver", ["WaitingAwake", "PlayerKeys", "TvTokens"], ["Waiting"]),
    ):
        base = ROOT / module / "src"
        package = "com/jinyule/mirror/" + module
        sources.extend(base / "main/java" / package / (c + ".java") for c in classes)
        for name in properties:
            test = package + "/" + name + "HistoryPropertyTest"
            sources.append(base / "test/java" / (test + ".java"))
            tests.append(test.replace("/", "."))
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["javac", "-encoding", "UTF-8", "-proc:none", "-cp",
                        os.pathsep.join([android, *libs]), "-d", tmp, *sources], check=True)
        for seed in (None, -42, *(case[1] for case in BEFORE)):
            print("prop.seed =", seed if seed is not None else "default", flush=True)
            opts = [] if seed is None else [f"-Dprop.seed={seed}"]
            subprocess.run(["java", *opts, "-cp", os.pathsep.join([tmp, *libs]),
                            "org.junit.runner.JUnitCore", *tests], check=True)
    if before:
        reproduce(android, libs, sources[0])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--show", metavar="SHA", help="show the change paths and exact current test locations")
    parser.add_argument("--groups", action="store_true", help="group SHA prefixes by test method")
    parser.add_argument("--replay", action="store_true", help="compile and run only the new Java properties")
    parser.add_argument("--before", action="store_true", help="also check three pre-fix parent revisions")
    args = parser.parse_args()
    audit(args.show, args.groups)
    if args.replay or args.before:
        replay(args.before)
