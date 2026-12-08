#!/usr/bin/env python3
"""Opt-in Linux integration: starts/stops only a temporary, isolated Herdr.

Run: python3 tests/herdr_autostart_test.py --relay build/pibridge-autostart
Requires herdr on PATH. Never targets the user's existing Herdr socket.
"""
import argparse
import concurrent.futures
import json
import os
from pathlib import Path
import select
import shutil
import socket
import subprocess
import tempfile
import time


def request(process, request_id, method, params):
    process.stdin.write(json.dumps(dict(id=request_id, method=method, params=params)) + "\n")
    process.stdin.flush()
    deadline = time.monotonic() + 15
    line = bytearray()
    while time.monotonic() < deadline:
        if not select.select([process.stdout], [], [], max(0, deadline - time.monotonic()))[0]:
            break
        chunk = os.read(process.stdout.fileno(), 1)
        if not chunk:
            raise AssertionError("relay exited before reply: " + process.stderr.read())
        if chunk != b"\n":
            line.extend(chunk)
            continue
        reply = json.loads(line)
        line.clear()
        if reply.get("id") == request_id:
            return reply
    raise AssertionError("relay request timed out")


def rpc(path, method):
    with socket.socket(socket.AF_UNIX) as s:
        s.settimeout(3)
        s.connect(str(path))
        s.sendall(json.dumps(dict(id="integration", method=method, params={})).encode() + b"\n")
        return json.loads(s.makefile().readline())


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--relay", required=True, type=Path)
    args = parser.parse_args()
    relay = str(args.relay.resolve())
    herdr = shutil.which("herdr")
    assert herdr, "herdr must be installed for this opt-in integration"
    with tempfile.TemporaryDirectory(prefix="pb-boot-") as home:
        root = Path(home)
        bridge = root / "bridge"
        bridge.mkdir(mode=0o700)
        target = root / "herdr.sock"
        env = {k: v for k, v in os.environ.items() if not k.startswith("HERDR_")}
        env.update(HOME=home, XDG_CONFIG_HOME=home + "/.config", HERDR_SOCKET_PATH=str(target),
                   PIBRIDGE_DIR=str(bridge), SHELL="/bin/sh")
        clients = []
        server_pids = set()
        try:
            for _ in range(4):
                clients.append(subprocess.Popen([relay, "relay"], env=env, stdin=subprocess.PIPE,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1))
            with concurrent.futures.ThreadPoolExecutor() as pool:
                replies = list(pool.map(lambda p: request(p, "hello", "hello", dict(protocol=1)), clients))
            assert all(r.get("result", {}).get("protocol") == 1 for r in replies), replies
            for p in clients:
                children = Path(f"/proc/{p.pid}/task/{p.pid}/children").read_text().split()
                server_pids.update(map(int, children))
                assert "result" in request(p, "sessions", "sessions.list", {})
            assert len(server_pids) == 1, server_pids
            pid = next(iter(server_pids))
            stat = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
            assert int(stat[3]) == pid and int(stat[4]) == 0, "server must own its session without a tty"
            assert "snapshot" in rpc(target, "session.snapshot")["result"]
            print("PASS: four simultaneous connections start exactly one real headless Herdr")
            print("PASS: hello stdout contains JSON only; sessions.list succeeds")
            for p in clients:
                p.stdin.close()
                p.wait(timeout=12)
                assert p.returncode == 0, p.stderr.read()
            os.kill(pid, 0)
            assert "snapshot" in rpc(target, "session.snapshot")["result"]
            print("PASS: server survives all relay/SSH-command exits, setsid with no controlling tty")
            logs = list(bridge.glob("*-startup.log"))
            assert len(logs) == 1
            original_log = logs[0].read_bytes()
            assert logs[0].stat().st_mode & 0o777 == 0o600
            p = subprocess.Popen([relay, "relay"], env=env, stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
            clients.append(p)
            assert "result" in request(p, "hello", "hello", dict(protocol=1))
            assert not Path(f"/proc/{p.pid}/task/{p.pid}/children").read_text().strip()
            p.stdin.close()
            p.wait(timeout=12)
            assert original_log == logs[0].read_bytes()
            os.kill(pid, 0)
            print("PASS: reconnect reuses the existing server without another launch or log writes")
            missing = env | {"PATH": "", "HERDR_SOCKET_PATH": str(root / "missing.sock")}
            p = subprocess.Popen([relay, "relay"], env=missing, stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1)
            clients.append(p)
            error = request(p, "hello", "hello", dict(protocol=1))
            assert "herdr_not_installed" in error.get("error", {}).get("message", ""), error
            p.stdin.close()
            p.wait(timeout=12)
            print("PASS: missing herdr is returned as a structured hello error; no auto-install")
        finally:
            for p in clients:
                if p.poll() is None:
                    p.terminate()
                    p.wait(timeout=12)
            # Explicitly scoped to the socket created in this temporary home.
            if target.exists():
                stopped = subprocess.run([herdr, "server", "stop"], env=env, text=True,
                                         capture_output=True, timeout=10)
                assert stopped.returncode == 0, stopped.stderr
            for pid in server_pids:
                deadline = time.monotonic() + 5
                while Path(f"/proc/{pid}").exists() and time.monotonic() < deadline:
                    if Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()[0] == "Z":
                        break
                    time.sleep(0.05)
            print("PASS: isolated test server stopped; production Herdr was not targeted")


if __name__ == "__main__":
    main()
