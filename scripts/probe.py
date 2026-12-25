#!/usr/bin/env python3
"""Runs a provider probe on one explicit device and correlates it with aggregate traffic counters.

Only aggregate byte counters, free space and the app's own redacted report are read. Output has no
serial, account, name, URI or document id.
"""
import argparse, bisect, json, pathlib, re, subprocess, sys, threading, time

APP = "dev.cloudtv.bridge"
RUNNER = f"{APP}.test/androidx.test.runner.AndroidJUnitRunner"
DRIVE = "com.google.android.apps.docs"
GMS = "com.google.android.gms"
PRIVATE = pathlib.Path(__file__).resolve().parent.parent / ".private"

SAMPLER = r"""
while :; do
  read up rest < /proc/uptime
  echo "T $up"
  dumpsys netstats | awk '/^  [A-Za-z]+:$/{section=$1} section=="mAppUidStatsMap:"{print "U", $0} section=="mIfaceStatsMap:"{print "I", $0}'
  df -k /data | tail -1 | while read a b c d e; do echo "F $d"; done
  sleep 0.2
done
"""


class Device:
    def __init__(self, serial):
        self.base = ["adb", "-s", serial]

    def shell(self, *args, check=False):
        done = subprocess.run([*self.base, "shell", *args], capture_output=True, text=True)
        if check and done.returncode:
            sys.exit(f"adb shell failed: {args[0]}")
        return done.stdout

    def uid(self, package):
        found = re.search(rf"package:{re.escape(package)} uid:(\d+)", self.shell("pm", "list", "packages", "-U", package))
        return int(found.group(1)) if found else None


class Sampler(threading.Thread):
    """Streams (monotonic ms, {uid: rx}, wifi rx, free KiB) samples from the device."""

    def __init__(self, device, uids):
        super().__init__(daemon=True)
        self.uids, self.samples = uids, []
        self.process = subprocess.Popen([*device.base, "shell", SAMPLER], stdout=subprocess.PIPE, text=True)

    def run(self):
        current = None
        for line in self.process.stdout:
            parts = line.split()
            if len(parts) >= 2 and parts[0] == "T":
                current = {"t": int(float(parts[1]) * 1000), "rx": {}, "wifi": None, "free": None}
            elif current is None or len(parts) < 2:
                continue
            elif parts[0] == "F" and parts[1].isdigit():
                current["free"] = int(parts[1]) * 1024
                self.samples.append(current)
                current = None
            elif parts[0] == "U" and len(parts) == 6 and parts[1].isdigit() and int(parts[1]) in self.uids:
                current["rx"][int(parts[1])] = int(parts[2])
            elif parts[0] == "I" and len(parts) == 7 and parts[2] == "wlan0" and parts[3].isdigit():
                current["wifi"] = int(parts[3])

    def stop(self):
        self.process.terminate()

    def between(self, start, end):
        """Counter deltas from the last sample before [start] to the first one after [end]."""
        times = [s["t"] for s in self.samples]
        a = max(bisect.bisect_right(times, start) - 1, 0)
        b = min(bisect.bisect_left(times, end), len(times) - 1)
        first, last = self.samples[a], self.samples[b]
        rx = {name: last["rx"].get(uid, 0) - first["rx"].get(uid, 0) for uid, name in self.uids.items()}
        wifi = None if None in (first["wifi"], last["wifi"]) else last["wifi"] - first["wifi"]
        return {"rx": rx, "wifiRx": wifi, "freeDelta": last["free"] - first["free"]}


def instrument(device, test, extras):
    args = ["am", "instrument", "-w", "-e", "class", f"dev.cloudtv.app.ProviderProbeTest#{test}"]
    for key, value in extras.items():
        args += ["-e", key, str(value)]
    output = device.shell(*args, RUNNER)
    report = device.shell("run-as", APP, "cat", "files/probe-report.json")
    device.shell("run-as", APP, "rm", "-f", "files/probe-report.json")
    if not report.strip().startswith("{"):
        # Class names only: provider messages can carry names or ids.
        sys.exit("probe produced no report: " + ", ".join(sorted(set(re.findall(r"\b[\w.]+(?:Exception|Error)\b", output)))))
    # Kept privately before any analysis: a cold trial cannot be repeated.
    PRIVATE.mkdir(exist_ok=True)
    (PRIVATE / f"probe-{int(time.time())}.json").write_text(report)
    return json.loads(report), "OK (" in output


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="adb serial of the test phone")
    parser.add_argument("--json", action="store_true", help="print the merged report as JSON")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("list", help="list one level of the granted folder")
    read = commands.add_parser("read", help="bounded random reads over one document")
    read.add_argument("target", help="fixture:ID, tree:N or video:N")
    read.add_argument("--tail-first", action="store_true")
    read.add_argument("--baseline", type=int, default=15)
    read.add_argument("--after", type=int, default=30)
    options = parser.parse_args()
    device = Device(options.serial)
    device.shell("am", "force-stop", APP)

    if options.command == "list":
        report, passed = instrument(device, "listGrantedTree", {"probe": "list"})
        print(json.dumps(report, indent=2))
        sys.exit(0 if passed else 1)

    uids = {device.uid(APP): "app", device.uid(DRIVE): "drive", device.uid(GMS): "gms"}
    uids.pop(None, None)
    sampler = Sampler(device, uids)
    sampler.start()
    deadline = time.time() + 5
    while len(sampler.samples) < 3 and time.time() < deadline:
        time.sleep(0.1)
    if len(sampler.samples) < 3 or sampler.samples[-1]["wifi"] is None or not sampler.samples[-1]["rx"]:
        sampler.stop()
        sys.exit("traffic counters are not readable; refusing to spend a cold trial")
    try:
        report, passed = instrument(device, "boundedReads", {
            "probe": "read", "target": options.target, "tailFirst": str(options.tail_first).lower(),
            "baseline": options.baseline, "after": options.after,
        })
    finally:
        sampler.stop()
    (PRIVATE / f"samples-{int(time.time())}.json").write_text(json.dumps(
        [{**s, "rx": {uids[u]: v for u, v in s["rx"].items()}} for s in sampler.samples]))
    if not sampler.samples:
        sys.exit("no traffic samples were collected; the raw report is in .private/")
    for step in report["steps"]:
        step["counters"] = sampler.between(step["startMs"], step["startMs"] + step["ms"])
    active = [s for s in report["steps"] if s["name"] not in ("baseline", "afterClose")]
    report["activeTotal"] = sampler.between(active[0]["startMs"], active[-1]["startMs"] + active[-1]["ms"])
    report["samples"] = len(sampler.samples)
    span = sampler.samples[-1]["t"] - sampler.samples[0]["t"]
    report["sampleGranularityMs"] = round(span / max(len(sampler.samples) - 1, 1))

    if options.json:
        print(json.dumps(report, indent=2))
    else:
        mib = lambda n: "n/a" if n is None else f"{n / 1048576:.2f}"
        for key, value in report.items():
            if key not in ("steps", "activeTotal"):
                print(f"{key}: {value}")
        print(f"{'step':16}{'ok':>6}{'ms':>8}{'drive MiB':>11}{'app MiB':>9}{'gms MiB':>9}{'wifi MiB':>10}{'free MiB':>10}")
        for step in [*report["steps"], {"name": "ACTIVE TOTAL", "ms": active[-1]["startMs"] + active[-1]["ms"] - active[0]["startMs"], "counters": report["activeTotal"]}]:
            c = step["counters"]
            print(f"{step['name']:16}{str(step.get('ok', '-')):>6}{step['ms']:>8}{mib(c['rx'].get('drive')):>11}{mib(c['rx'].get('app')):>9}"
                  f"{mib(c['rx'].get('gms')):>9}{mib(c['wifiRx']):>10}{mib(c['freeDelta']):>10}" + (f"  {step['error']}" if "error" in step else ""))
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
