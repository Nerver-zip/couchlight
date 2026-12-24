#!/usr/bin/env python3
"""Plays a published video the way a renderer does, in real time, and counts stalls.

Sequence: play, pause 30 s with the connection open, resume, jump to 80 %, return to 20 %, then
play without interruption. This is evidence about the server only, never about a real TV.
"""
import argparse, http.client, json, subprocess, sys, threading, time, urllib.parse

from lan_check import DEVICE, Server, discover


class Player:
    """Keeps up to [ahead] seconds buffered and consumes at the average bitrate of the file."""

    def __init__(self, server, path, size, duration, ahead=8.0):
        self.server, self.path, self.size = server, path, size
        self.rate, self.ahead = size / duration, ahead
        self.stalls, self.stalled, self.received = 0, 0.0, 0

    def open(self, fraction):
        self.position = int(self.size * fraction)
        self.connection = http.client.HTTPConnection(self.server.host, self.server.port, timeout=30)
        start = time.monotonic()
        self.connection.request("GET", self.path, headers={"Range": f"bytes={self.position}-", "transferMode.dlna.org": "Streaming"})
        self.response = self.connection.getresponse()
        assert self.response.status == 206, self.response.status
        self.buffered = 0.0
        # A renderer shows a picture after roughly one second of media.
        while self.buffered < 1.0:
            self._fill()
        return time.monotonic() - start

    def _fill(self):
        data = self.response.read1(1 << 16)
        if not data:
            raise EOFError
        self.received += len(data)
        self.buffered += len(data) / self.rate

    def play(self, seconds):
        clock = time.monotonic()
        end = clock + seconds
        try:
            while clock < end:
                if self.buffered < self.ahead:
                    self._fill()
                else:
                    time.sleep(0.05)
                now = time.monotonic()
                self.buffered -= now - clock
                if self.buffered < 0:
                    self.stalls += 1
                    self.stalled -= self.buffered
                    self.buffered = 0.0
                clock = now
            return True
        except EOFError:
            return False

    def close(self):
        self.connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--duration", type=float, required=True, help="duration of the chosen video in seconds")
    parser.add_argument("--item", type=int, default=-1, help="index of the published video, default the last one")
    parser.add_argument("--final", type=float, default=600, help="seconds of uninterrupted play at the end")
    parser.add_argument("--pause", type=float, default=30)
    parser.add_argument("--serial", help="turn this phone's screen off first and sample its memory and battery")
    options = parser.parse_args()
    sys.stdout.reconfigure(line_buffering=True)

    adb = lambda *a: subprocess.run(["adb", "-s", options.serial, "shell", *a], capture_output=True, text=True).stdout
    found = discover("CloudTvBridge", 15)
    if not found:
        sys.exit("FAIL  server not found")
    server = Server(found[1]["location"])
    _, resource, path = list(server.walk())[options.item]
    peak, screen_on, done = [0], [0], threading.Event()
    if options.serial:
        adb("input", "keyevent", "KEYCODE_SLEEP")
        time.sleep(3)
        print("screen:", next((l.strip() for l in adb("dumpsys", "power").splitlines() if "mWakefulness=" in l), "?"))
        def sample():
            while not done.is_set():
                for line in adb("dumpsys", "meminfo", "dev.cloudtv.bridge").splitlines():
                    if "TOTAL PSS:" in line:
                        peak[0] = max(peak[0], int(line.split()[2]))
                if "mWakefulness=Awake" in adb("dumpsys", "power"):
                    screen_on[0] += 1
                done.wait(10)
        threading.Thread(target=sample, daemon=True).start()

    player = Player(server, path, int(resource.get("size")), options.duration)
    print(f"bitrate {player.rate * 8 / 1e6:.1f} Mb/s")
    ok = True
    print(f"first data    {player.open(0):.2f} s"); ok &= player.play(20)
    before = player.stalls
    time.sleep(options.pause)
    ok &= player.play(20)
    print(f"pause {options.pause:.0f} s   {'resumed on the same connection' if ok else 'FAILED'}, {player.stalls - before} stalls")
    for fraction in (0.8, 0.2):
        player.close()
        print(f"seek to {fraction:.0%}   {player.open(fraction):.2f} s"); ok &= player.play(15)
    ok &= player.play(options.final)
    player.close()
    done.set()
    print(f"continuous    {options.final:.0f} s, {player.stalls} stalls in total ({player.stalled:.2f} s), {player.received / 1048576:.0f} MiB received")
    again = discover("CloudTvBridge", 10, DEVICE)
    print(f"rediscovery   {again[0]:.2f} s" if again else "rediscovery   FAILED")
    if options.serial:
        print(f"peak PSS      {peak[0] / 1024:.0f} MiB")
        print("screen        " + ("off the whole time" if screen_on[0] == 0 else f"was ON in {screen_on[0]} samples, so this is no screen-off evidence"))
    ok = bool(ok and player.stalls == 0 and again and screen_on[0] == 0)
    print("PASS" if ok else "FAIL")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
