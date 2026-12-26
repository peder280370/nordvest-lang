#!/usr/bin/env python3
"""Builds and times the performance tests: Nordvest against C and Java.

    tests/performance/run.py                 every test
    tests/performance/run.py nbody sieve     the named tests
    tests/performance/run.py --runs 5        best of five runs instead of three
    tests/performance/run.py --markdown      print the table as Markdown
    tests/performance/run.py --record        rewrite each test's expected output from the C program

A test is a directory holding <name>.nv, <name>.c and Main.java, which must all print
the text in `expected`. Further <name>_<variant>.nv files are Nordvest variants (simd,
asm, par). A test named gpu_… is timed on the graphics processor and again with
NV_GPU=off. Each program is run once to warm up and then several times; the best
wall-clock time and the largest resident memory are reported. See README.md for how to read the numbers.
"""

import argparse
import math
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
BUILD = HERE / "build"
CC = os.environ.get("CC", "clang")
CFLAGS = os.environ.get("CFLAGS", "-O3 -ffp-contract=off").split()
RSS_UNIT = 1 if sys.platform == "darwin" else 1024      # ru_maxrss: bytes on macOS, kilobytes on Linux


class Implementation:
    def __init__(self, label, command, env=None):
        self.label = label          # "C", "Java", "Nordvest", "Nordvest (simd)"
        self.command = command      # argv, or None when the build failed
        self.env = env              # what to add to the environment, if anything
        self.seconds = None
        self.memory = None
        self.problem = None         # why there is no time


REBUILD = False     # set by --rebuild


def build(argv, cwd=None):
    """Runs a build step. Returns None, or what went wrong."""
    try:
        done = subprocess.run(argv, cwd=cwd, capture_output=True, text=True)
    except FileNotFoundError:
        return f"{argv[0]} not found"
    if done.returncode != 0:
        lines = (done.stderr + done.stdout).strip().splitlines()
        return "build failed: " + (lines[0] if lines else f"exit {done.returncode}")
    return None


def implementations(test, nordvest_only=False):
    """Builds everything a test directory holds; with nordvest_only, the Nordvest programs alone."""
    name = test.name
    out = BUILD / name
    out.mkdir(parents=True, exist_ok=True)
    found = []

    def add(label, argv, command, product, sources):
        """Builds unless the product is newer than everything it is made from."""
        impl = Implementation(label, command)
        fresh = not REBUILD and product.exists() and all(product.stat().st_mtime > s.stat().st_mtime for s in sources)
        if not fresh:
            impl.problem = build(argv)
            if impl.problem is None:
                product.touch()
        found.append(impl)

    c_source = test / f"{name}.c"
    if c_source.exists() and not nordvest_only:
        binary = out / "c"
        add("C", [CC, *CFLAGS, str(c_source), "-o", str(binary), "-lm", "-pthread"], [str(binary)], binary, [c_source])

    if (test / "Main.java").exists() and not nordvest_only:
        classes = out / "java"
        if shutil.which("javac") and shutil.which("java"):
            add("Java", ["javac", "-d", str(classes), str(test / "Main.java")], ["java", "-cp", str(classes), "Main"],
                classes / "Main.class", [test / "Main.java"])
        else:
            impl = Implementation("Java", None)
            impl.problem = "no JDK on PATH"
            found.append(impl)

    sources = sorted(test.glob("*.nv"), key=lambda p: (p.stem != name, p.stem))
    for source in sources:
        variant = source.stem[len(name):].lstrip("_")
        label = f"Nordvest ({variant})" if variant else "Nordvest"
        binary = out / source.stem
        # A gpu_ test is one program timed twice: on the graphics processor, and with its kernels on the
        # cores (NV_GPU=off), which is also how it runs where there is no Metal. Neither is the plain
        # "Nordvest" that the means at the end are taken over.
        on_gpu = name.startswith("gpu_") and not variant
        add("Nordvest (gpu)" if on_gpu else label, [str(REPO / "nv"), "build", str(source), "-o", str(binary), "--release"], [str(binary)],
            binary, [source, REPO / "tools" / "build" / "libs" / "nv.jar"])
        if on_gpu:
            off = Implementation("Nordvest (gpu off)", [str(binary)], {"NV_GPU": "off"})
            off.problem = found[-1].problem
            found.append(off)
    return found


def run_once(command, env=None):
    """Runs a program. Returns (seconds, peak resident bytes, stdout, exit status)."""
    started = time.perf_counter()
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                               env={**os.environ, **env} if env else None)
    output = process.stdout.read()
    _, status, usage = os.wait4(process.pid, 0)
    seconds = time.perf_counter() - started
    process.returncode = status
    process.stdout.close()
    return seconds, usage.ru_maxrss * RSS_UNIT, output.decode("utf-8", "replace"), status


def measure(impl, expected, runs):
    if impl.problem:
        return
    # The first run is not timed: the system checks a new binary the first time it starts.
    for attempt in range(runs + 1):
        seconds, memory, output, status = run_once(impl.command, impl.env)
        if status != 0:
            impl.problem = "killed or failed" if not os.WIFEXITED(status) else f"exit {os.WEXITSTATUS(status)}"
            return
        if expected is not None and output != expected:
            impl.problem = "wrong output"
            return
        if attempt == 0:
            continue
        impl.seconds = seconds if impl.seconds is None else min(impl.seconds, seconds)
        impl.memory = memory if impl.memory is None else max(impl.memory, memory)


def megabytes(n):
    return f"{n / (1024 * 1024):.0f} MB" if n >= 10 * 1024 * 1024 else f"{n / (1024 * 1024):.1f} MB"


def geometric_mean(values):
    return math.exp(sum(math.log(v) for v in values) / len(values)) if values else None


def main():
    parser = argparse.ArgumentParser(description="Time the Nordvest performance tests against C and Java.")
    parser.add_argument("tests", nargs="*", help="test directories to run (default: all)")
    parser.add_argument("--runs", type=int, default=3, help="runs per program; the best time counts (default 3)")
    parser.add_argument("--markdown", action="store_true", help="print the results as a Markdown table")
    parser.add_argument("--rebuild", action="store_true", help="build every program again, also those that are up to date")
    parser.add_argument("--record", action="store_true", help="write each test's expected output from the C program")
    parser.add_argument("--nordvest", action="store_true",
                        help="time the Nordvest programs only: to look for a regression after changing the compiler, against the README's table")
    args = parser.parse_args()
    if args.nordvest and args.record:
        sys.exit("--record writes the expected output from the C program, which --nordvest leaves out")
    global REBUILD
    REBUILD = args.rebuild

    if not (REPO / "tools" / "build" / "libs" / "nv.jar").exists():
        sys.exit("nv.jar is missing: run ./gradlew :tools:fatJar first")

    tests = sorted(d for d in HERE.iterdir() if d.is_dir() and (d / f"{d.name}.nv").exists())
    if args.tests:
        unknown = set(args.tests) - {t.name for t in tests}
        if unknown:
            sys.exit("no such test: " + ", ".join(sorted(unknown)))
        tests = [t for t in tests if t.name in args.tests]

    results = []
    for number, test in enumerate(tests, 1):
        print(f"[{number:>{len(str(len(tests)))}}/{len(tests)}] {test.name} ...", file=sys.stderr, flush=True)
        impls = implementations(test, args.nordvest)
        expected_file = test / "expected"
        if args.record:
            c = next((i for i in impls if i.label == "C" and not i.problem), None)
            if c is None:
                sys.exit(f"{test.name}: the C program did not build, nothing to record")
            expected_file.write_text(run_once(c.command)[2])
        expected = expected_file.read_text() if expected_file.exists() else None
        for impl in impls:
            measure(impl, expected, args.runs)
        results.append((test.name, impls))

    failed = False
    if args.markdown:
        print("| Test | Implementation | Time | vs C | Memory |")
        print("|---|---|---:|---:|---:|")
    else:
        print(f"{'test':<21}{'implementation':<20}{'time':>10}{'vs C':>9}{'memory':>11}")
    for name, impls in results:
        c = next((i for i in impls if i.label == "C"), None)
        base = c.seconds if c else None
        for n, impl in enumerate(impls):
            shown = name if n == 0 else ""
            if impl.seconds is None:
                failed = True
                row = (shown, impl.label, impl.problem, "", "")
            else:
                ratio = f"{impl.seconds / base:.2f}x" if base else ""
                row = (shown, impl.label, f"{impl.seconds:.3f} s", ratio, megabytes(impl.memory))
            if args.markdown:
                print("| " + " | ".join(row) + " |")
            else:
                print(f"{row[0]:<21}{row[1]:<20}{row[2]:>10}{row[3]:>9}{row[4]:>11}")
        if not args.markdown:
            print()

    def ratios(label, against):
        out = []
        for _, impls in results:
            times = {i.label: i.seconds for i in impls if i.seconds is not None}
            if label in times and against in times:
                out.append(times[label] / times[against])
        return out

    print()
    for label, against in (("Nordvest", "C"), ("Java", "C"), ("Nordvest", "Java")):
        values = ratios(label, against)
        if values:
            line = f"{label} takes {geometric_mean(values):.2f}x the time of {against} (geometric mean of {len(values)} tests)"
            print(("- " if args.markdown else "") + line)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
