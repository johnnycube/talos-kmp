#!/usr/bin/env python3
"""One throwaway Talos machine in QEMU, for the tests that really reboot and shut a machine down (LiveVmWriteTest).

    python3 compatibility/talos_vm.py create DIR     make and boot it; DIR must not exist. Takes a few minutes
    python3 compatibility/talos_vm.py start DIR      power it on again after a shutdown
    python3 compatibility/talos_vm.py wait DIR       wait until it runs and is ready
    python3 compatibility/talos_vm.py status DIR
    python3 compatibility/talos_vm.py destroy DIR    stop it and delete DIR, also after a failed create

It needs /dev/kvm, qemu-system-x86_64, qemu-img, zstd and systemd-run, and no root. What makes it safe:

- The machine is made here and gets no other name than the one made here: a random hostname, a random SMBIOS UUID and a
  new Talos CA, written to DIR/run.properties. The test writes to nothing that does not show all of them
  (VmWriteGuard).
- It has QEMU's user network: no bridge, no address in your network. Only its apid is reachable, on 127.0.0.1.
- While it is set up it may reach the internet, for the Kubernetes images. Then it is powered off and boots again cut
  off from everything (`restrict=on`), before DIR/run.properties exists: no call it gets can go on to another machine.
- Every talosctl call names the talosconfig in DIR. Your own talosconfig and kubeconfig are neither read nor written.
- systemd ends it after four hours, should nobody destroy it.

DIR/timeline.log has what was seen from outside, with times: QEMU's reset, shutdown and end, and the boot id of the
kernel that runs, asked every second with `talosctl`. A reboot by kexec gives a new boot id and no reset.
DIR holds the machine's keys: it is made for you alone (mode 0700) and deleted by destroy.
"""
import base64
import datetime
import hashlib
import json
import os
import pathlib
import re
import secrets
import shutil
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time
import urllib.request
import uuid

TALOS = "v1.14.8"
RELEASE = f"https://github.com/siderolabs/talos/releases/download/{TALOS}/"
# From the release's sha256sum.txt.
PINS = {
    "metal-amd64.raw.zst": "d7582bb97f3388d7593dc0cebf47c0ae6b7531238013178c1bb742872afd1e03",
    "talosctl-linux-amd64": "cb13f4841d9c41763bf5e95a8a069bfac5d5e914bb99d4d0f3d53ce3b63a7ece",
}
GUEST = "10.0.2.15"  # the address QEMU's user network gives its one guest
LINK = "enp0s2"  # its name on the q35 machine with the devices below
LIFETIME = "4h"
# No discovery service outside: its endpoint leads nowhere, and the machine is the one member it knows. The address, route
# and resolver are those of QEMU's user network, whose DHCP server names no gateway once it is cut off; without one Talos
# is never ready.
PATCH = """\
apiVersion: v1alpha1
kind: HostnameConfig
auto: off
hostname: {hostname}
---
apiVersion: v1alpha1
kind: TimeSyncConfig
enabled: false
---
apiVersion: v1alpha1
kind: DiscoveryServiceConfig
name: default
endpoint: https://127.0.0.1:1/
---
apiVersion: v1alpha1
kind: LinkConfig
name: {link}
addresses:
  - address: {guest}/24
routes:
  - gateway: 10.0.2.2
---
apiVersion: v1alpha1
kind: ResolverConfig
nameservers:
  - address: 10.0.2.3
---
apiVersion: v1alpha1
kind: UnattendedInstallConfig
$patch: delete
"""


def fail(text):
    raise SystemExit(f"talos_vm: {text}")


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def fetch(name):
    """A release file, checked against its pin, from the cache or the release."""
    cache = pathlib.Path(os.environ.get("XDG_CACHE_HOME") or pathlib.Path.home() / ".cache") / "talos-kmp-vm" / TALOS
    cache.mkdir(parents=True, exist_ok=True)
    path = cache / name
    if not path.exists() or sha256(path) != PINS[name]:
        print(f"fetching {name}")
        part = path.with_suffix(".part")
        with urllib.request.urlopen(RELEASE + name) as answer, open(part, "wb") as out:
            shutil.copyfileobj(answer, out)
        if sha256(part) != PINS[name]:
            part.unlink()
            fail(f"{name} is not the file of the release")
        part.replace(path)
    path.chmod(0o755)
    return path


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Vm:
    """The machine whose files are in [directory]."""

    def __init__(self, directory):
        self.dir = pathlib.Path(directory).absolute()
        self.state_file = self.dir / "vm.json"
        self.state = json.loads(self.state_file.read_text()) if self.state_file.exists() else None

    def need(self):
        if self.state is None:
            fail(f"{self.dir} is not a directory of this script")

    def save(self):
        self.state_file.write_text(json.dumps(self.state))

    def log(self, text):
        with open(self.dir / "timeline.log", "a") as f:
            f.write(f"{datetime.datetime.now().astimezone().isoformat(timespec='milliseconds')} {text}\n")

    def talosctl(self, *args, config="talosconfig", timeout=60, node=True):
        # A home of its own and both variables set: nothing of the user's is read or written.
        env = {"PATH": os.environ["PATH"], "HOME": str(self.dir), "KUBECONFIG": str(self.dir / "kubeconfig"),
               "TALOSCONFIG": str(self.dir / config)}
        command = [self.state["talosctl"], *args]
        if node:
            here = f"127.0.0.1:{self.state['port']}"
            # Without a certificate, in maintenance mode, the node is dialled itself.
            command += ["--talosconfig", str(self.dir / config), "-e", here, "-n", here if "--insecure" in args else "127.0.0.1"]
        return subprocess.run(command, env=env, capture_output=True, text=True, timeout=timeout)

    # --- QEMU

    def pid(self):
        """QEMU's process id, when that process still is this machine; None otherwise."""
        try:
            pid = int((self.dir / "qemu.pid").read_text())
            command = pathlib.Path(f"/proc/{pid}/cmdline").read_bytes().decode().split("\0")
        except (OSError, ValueError):
            return None
        return pid if f"uuid={self.state['uuid']}" in ",".join(command) else None

    def boot(self, cut_off):
        if self.pid():
            fail("it runs already")
        for name in ("qemu.pid", "qmp.sock"):
            (self.dir / name).unlink(missing_ok=True)
        (self.dir / "run.properties").unlink(missing_ok=True)
        net = f"user,id=n0,ipv6=off,hostfwd=tcp:127.0.0.1:{self.state['port']}-:50000" + (",restrict=on" if cut_off else "")
        unit = f"{self.state['hostname']}-{secrets.token_hex(3)}"
        command = [
            "systemd-run", "--user", "--scope", "--quiet", "--collect", f"--unit={unit}",
            "-p", "CPUQuota=200%", "-p", "MemoryHigh=4G", "-p", "IOWeight=10", "-p", f"RuntimeMaxSec={LIFETIME}",
            "nice", "-n", "10",
            "qemu-system-x86_64", "-name", self.state["hostname"], "-machine", "q35,accel=kvm", "-cpu", "host",
            "-smp", "2", "-m", "3072", "-smbios", f"type=1,uuid={self.state['uuid']}",
            "-drive", f"file={self.dir / 'disk.qcow2'},if=virtio,format=qcow2,discard=unmap",
            "-netdev", net, "-device", "virtio-net-pci,netdev=n0", "-device", "virtio-rng-pci",
            "-display", "none", "-serial", "none", "-monitor", "none",
            "-qmp", f"unix:{self.dir / 'qmp.sock'},server=on,wait=off",
            "-pidfile", str(self.dir / "qemu.pid"), "-daemonize",
        ]
        done = subprocess.run(command, capture_output=True, text=True)
        if done.returncode or not self.pid():
            fail(f"QEMU did not start: {done.stderr.strip()}")
        self.log(f"host: power on, {'cut off from every network' if cut_off else 'with the internet'}")
        watcher = subprocess.Popen([sys.executable, __file__, "watch", str(self.dir)], start_new_session=True,
                                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=open(self.dir / "watch.err", "a"))
        self.state["watcher"] = watcher.pid
        self.save()

    def stop(self):
        """Ends QEMU, only if the process is this machine."""
        for sig in (signal.SIGTERM, signal.SIGKILL):
            pid = self.pid()
            if pid is None:
                return
            os.kill(pid, sig)
            for _ in range(50):
                if self.pid() is None:
                    return
                time.sleep(0.2)
        fail("QEMU does not end")

    # --- what the commands do

    def create(self):
        if self.dir.exists():
            fail(f"{self.dir} exists")
        for tool in ("qemu-system-x86_64", "qemu-img", "zstd", "systemd-run"):
            if not shutil.which(tool):
                fail(f"{tool} is missing")
        if not os.access("/dev/kvm", os.R_OK | os.W_OK):
            fail("/dev/kvm cannot be used")
        talosctl, image = fetch("talosctl-linux-amd64"), fetch("metal-amd64.raw.zst")
        self.dir.mkdir(mode=0o700, parents=True)
        hostname = f"w1-{secrets.token_hex(6)}"
        self.state = {"hostname": hostname, "uuid": str(uuid.uuid4()), "port": free_port(), "talosctl": str(talosctl)}
        self.save()
        raw = self.dir / "disk.raw"
        subprocess.run(["zstd", "-dq", "--sparse", str(image), "-o", str(raw)], check=True)
        subprocess.run(["qemu-img", "convert", "-O", "qcow2", str(raw), str(self.dir / "disk.qcow2")], check=True)
        raw.unlink()
        subprocess.run(["qemu-img", "resize", "-q", str(self.dir / "disk.qcow2"), "12G"], check=True)
        (self.dir / "patch.yaml").write_text(PATCH.format(hostname=hostname, guest=GUEST, link=LINK))
        made = self.talosctl("gen", "config", hostname, f"https://{GUEST}:6443", "--additional-sans", "127.0.0.1",
                             "--with-docs=false", "--with-examples=false", "--config-patch", f"@{self.dir / 'patch.yaml'}",
                             "--output-types", "controlplane,talosconfig", "-o", str(self.dir / "config"), node=False)
        if made.returncode:
            fail(f"no config: {made.stderr.strip()}")
        (self.dir / "config" / "talosconfig").rename(self.dir / "talosconfig")

        self.boot(cut_off=False)
        self.until("maintenance mode", 180, lambda: "maintenance" in self.talosctl("get", "machinestatus", "--insecure", timeout=10).stdout)
        self.until("the config", 60, lambda: self.talosctl("apply-config", "--insecure", "-f",
                   str(self.dir / "config" / "controlplane.yaml")).returncode == 0)
        self.until("etcd's bootstrap", 400, lambda: self.talosctl("bootstrap").returncode == 0)
        self.wait(600)
        self.until("the Kubernetes pods", 600, self.pods_run)
        # Off and on again, without a network this time. QEMU is told, not Talos: the first write is the test's.
        self.log("host: ACPI power button, to boot again cut off")
        self.qmp("system_powerdown")
        self.until("the power-off", 300, lambda: self.pid() is None)
        self.boot(cut_off=True)
        self.wait(600)
        self.until("etcd", 300, lambda: self.talosctl("etcd", "status").returncode == 0)
        for role in ("reader", "operator"):
            made = self.talosctl("config", "new", str(self.dir / role), "--roles", f"os:{role}")
            if made.returncode:
                fail(f"no {role} talosconfig: {made.stderr.strip()}")
        self.name_contexts()
        self.write_run()
        print(f"{hostname} runs on 127.0.0.1:{self.state['port']}, see {self.dir / 'run.properties'}")

    def name_contexts(self):
        """The talosconfigs name the forwarded port and the machine's own loopback, and nothing else."""
        for name in ("talosconfig", "reader", "operator"):
            path = self.dir / name
            for what, value in (("endpoint", f"127.0.0.1:{self.state['port']}"), ("node", "127.0.0.1")):
                done = self.talosctl("config", what, value, "--talosconfig", str(path), node=False)
                if done.returncode:
                    fail(f"{name}: {done.stderr.strip()}")
            path.chmod(0o600)

    def write_run(self):
        """What the guard compares the machine with: made here, not asked from the machine. Only while it is cut off."""
        ca = re.search(r"^\s+ca: (\S+)$", (self.dir / "talosconfig").read_text(), re.M).group(1)
        fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(base64.b64decode(ca).decode())).hexdigest()
        part = self.dir / "run.part"
        part.write_text(f"hostname={self.state['hostname']}\nuuid={self.state['uuid']}\ncaSha256={fingerprint}\n"
                        f"port={self.state['port']}\nguestAddress={GUEST}\ntalos={TALOS}\nrestrict=on\npid={self.pid()}\n")
        part.rename(self.dir / "run.properties")

    def machine_status(self):
        done = self.talosctl("get", "machinestatus", "-o", "json", timeout=10)
        return json.loads(done.stdout)["spec"] if done.returncode == 0 else None

    def wait(self, seconds):
        def ready():
            status = self.machine_status()
            # Talos says ready for some seconds before it knows its static pods, so those are asked as well.
            pods = self.talosctl("get", "staticpodstatus", timeout=10).stdout.split().count("True")
            return status and status["stage"] == "running" and status["status"]["ready"] and pods == 3
        self.until("running and ready", seconds, ready)

    def pods_run(self):
        done = self.talosctl("get", "staticpodstatus", "-o", "json", timeout=20)
        containers = self.talosctl("containers", "-k", timeout=20).stdout
        return done.returncode == 0 and all(
            re.search(rf"kube-system/{pod}\S*:{name}\S*\s.*CONTAINER_RUNNING", containers)
            for pod, name in (("coredns", "coredns"), ("kube-flannel", "kube-flannel"), ("kube-proxy", "kube-proxy"),
                              ("kube-apiserver", "kube-apiserver")))

    def until(self, what, seconds, test):
        print(f"waiting for {what}", flush=True)
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            try:
                if test():
                    return
            except (subprocess.TimeoutExpired, ValueError, KeyError):
                pass
            time.sleep(1)
        fail(f"no {what} within {seconds} s")

    def qmp(self, command):
        with socket.socket(socket.AF_UNIX) as s:
            s.settimeout(10)
            s.connect(str(self.dir / "control.sock"))
            s.sendall(command.encode())
            s.recv(16)

    def destroy(self):
        self.need()
        self.stop()
        shutil.rmtree(self.dir)
        print(f"{self.state['hostname']} is gone")

    # --- the view from outside

    def watch(self):
        """Runs beside QEMU until it ends, and writes the timeline."""
        alive = lambda: self.pid() is not None
        monitor = socket.socket(socket.AF_UNIX)
        monitor.connect(str(self.dir / "qmp.sock"))
        monitor.sendall(b'{"execute":"qmp_capabilities"}\n')

        def events():
            for line in monitor.makefile():
                message = json.loads(line)
                if message.get("event") in ("RESET", "SHUTDOWN", "POWERDOWN", "STOP"):
                    at = message["timestamp"]
                    self.log(f"qemu: {message['event']} {json.dumps(message.get('data', {}))} at {at['seconds']}.{at['microseconds']:06}")
            self.log("qemu: ended")

        def boots():
            last = None
            while alive():
                start = time.monotonic()
                try:
                    done = self.talosctl("read", "/proc/sys/kernel/random/boot_id", timeout=2)
                    now = done.stdout.strip() if done.returncode == 0 else "no answer"
                except subprocess.TimeoutExpired:
                    now = "no answer"
                if now != last:
                    self.log(f"boot id: {now}")
                    last = now
                time.sleep(max(0.0, 1 - (time.monotonic() - start)))

        def control():
            path = self.dir / "control.sock"
            path.unlink(missing_ok=True)
            server = socket.socket(socket.AF_UNIX)
            server.bind(str(path))
            server.listen()
            while True:
                peer, _ = server.accept()
                with peer:
                    if peer.recv(64) == b"system_powerdown":
                        monitor.sendall(b'{"execute":"system_powerdown"}\n')
                        peer.sendall(b"ok")

        for target in (boots, control):
            threading.Thread(target=target, daemon=True).start()
        events()


def main(arguments):
    if len(arguments) != 2 or arguments[0] not in ("create", "start", "wait", "status", "destroy", "watch"):
        fail(__doc__)
    command, vm = arguments[0], Vm(arguments[1])
    if command == "create":
        return vm.create()
    vm.need()
    if command == "start":
        vm.boot(cut_off=True)
        vm.write_run()
    elif command == "wait":
        vm.wait(600)
    elif command == "status":
        print(f"{vm.state['hostname']}: {'QEMU runs' if vm.pid() else 'off'}, {vm.machine_status() if vm.pid() else ''}")
    elif command == "destroy":
        vm.destroy()
    else:
        vm.watch()


if __name__ == "__main__":
    main(sys.argv[1:])
