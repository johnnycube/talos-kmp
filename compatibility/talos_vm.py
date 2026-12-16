#!/usr/bin/env python3
"""One throwaway Talos machine in QEMU, or a control plane node and a worker, for the tests that really reboot and shut a
machine down (LiveVmWriteTest, and the live tests of apps built on this library).

    python3 compatibility/talos_vm.py create DIR     make and boot it; DIR must not exist. Takes a few minutes
    python3 compatibility/talos_vm.py create DIR --worker    the same with a second machine, a worker
    python3 compatibility/talos_vm.py pod DIR slow   run a pod on the worker that takes 60 s to stop; guarded: one that a
                                                     disruption budget keeps from being evicted as well; none: neither
    python3 compatibility/talos_vm.py calm DIR       let a worker that was rebooted often be ready quickly again
    python3 compatibility/talos_vm.py start DIR      power on again what is off, after a shutdown
    python3 compatibility/talos_vm.py wait DIR       wait until it runs and is ready
    python3 compatibility/talos_vm.py status DIR
    python3 compatibility/talos_vm.py destroy DIR    stop it and delete DIR; with --cache also the downloaded files

It needs Linux on x86-64, Python 3.11, /dev/kvm, qemu-system-x86_64, qemu-img, zstd and systemd-run, and no root. What
makes it safe:

- The machine is made here and gets no other name than the one made here: a random hostname, a random SMBIOS UUID and a
  new Talos CA, written to DIR/run.properties. The test writes to nothing that does not show all of them
  (VmWriteGuard).
- It has QEMU's user network: no bridge, no address in your network. Only its apid is reachable, on 127.0.0.1.
- That network is cut off (`restrict=on`) from the first boot on: the machine reaches neither this computer nor your
  network nor a name server. While it is set up it needs the Kubernetes images, so there is one way out, a proxy of this
  script's: it connects to port 443 of public addresses only and refuses loopback, private, link-local and other special
  ones, and IPv6. (Your router's own public address is a public one.) Then the machine is powered off and boots again without the
  proxy, before DIR/run.properties exists: no call it gets can go on to another machine.
- Every talosctl call names the talosconfig in DIR. Your own talosconfig and kubeconfig are neither read nor written.
- A create that fails or is interrupted (Ctrl+C, SIGTERM, a terminal that closes) destroys what it made, the keys too.
  Killed with SIGKILL it cannot. When a machine does not end, destroy deletes the keys and disks all the same and says
  what is left.
- A timer of your systemd session destroys it, with its disk and keys, four hours after its create, running or not (a
  suspended computer may not count the time it slept). When
  that session ends before (you log out), the machine ends with it, but DIR stays: destroy it yourself.

With --worker, the two machines have a cable of their own: unix datagram sockets in DIR between the two QEMU processes,
with 10.0.3.0/24 on it, which exists nowhere else. The worker has no other network once it is cut off and is reached
through the control plane node, as `-n 10.0.3.3`. While it is set up it has a port on 127.0.0.1 too, for its config. Each
machine then has 2 GB. The machines find each other through a discovery service that runs on the control plane node: the
public one would need a way out. That service is Sidero Labs's, under the Business Source License 1.1, which is no open
source licence: it runs here unchanged, for a throwaway test and nothing else; read the licence before you use it for more.
The certificate also names 10.0.2.2, this computer as an Android emulator on it sees it.

What is pinned: the Talos image and talosctl by their SHA-256, the discovery service and the pod's busybox by the digest of
their image. Not pinned: Kubernetes' own images, flannel and CoreDNS, which Talos takes by the tags its release names, and
what is installed on this computer (QEMU, zstd, systemd).

DIR/timeline.log, and DIR/worker/timeline.log for the worker, has what was seen from outside, with times: QEMU's reset,
shutdown and end, and the boot id of the kernel that runs, asked every second with `talosctl`. A
reboot by kexec gives a new boot id and no reset.
DIR holds the machine's keys: it is made for you alone (mode 0700) and deleted by destroy.
"""
import base64
import datetime
import hashlib
import ipaddress
import json
import os
import pathlib
import platform
import re
import secrets
import select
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
PROXY = "10.0.2.100:3128"  # an address of QEMU's user network that only the guest sees, see proxy()
DOWNLOAD_TIMEOUT = 60  # seconds without a byte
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
kind: EnvironmentConfig
variables:
  https_proxy: http://{proxy}
  no_proxy: localhost,127.0.0.1,{guest},10.96.0.0/12,10.244.0.0/16,.svc,.cluster.local
---
apiVersion: v1alpha1
kind: UnattendedInstallConfig
$patch: delete
"""
# The cable between two machines: its name on both (the device has a fixed slot), and who has which address on it.
CABLE = "enp0s8"
CONTROL_PLANE, WORKER = "10.0.3.2", "10.0.3.3"
WORKER_GUEST, WORKER_PROXY = "10.0.4.15", "10.0.4.100:3128"  # the worker's own user network while it is set up
EMULATOR_HOST = "10.0.2.2"
# Both by the digest of their image index, so for every platform and never another image. The discovery service is under the
# Business Source License 1.1: for this throwaway test only.
DISCOVERY = "ghcr.io/siderolabs/discovery-service:v1.1.5@sha256:93c5d8d99564228d172b774f4892f00ad1db61f9dd56011e2dc14c5286a229d5"
SLEEPER = "registry.k8s.io/e2e-test-images/busybox:1.37.0-1@sha256:0ffbe172f8d245c83f285c6992b452c53d085661e03ddfd3b484332026e6c8bb"
POD_LABEL = "talos-vm-pod"
PODS = ("slow", "guarded")
# Over PATCH, for both machines of a pair. The route's gateway is nobody: without one Talos is never ready, and flannel
# takes the link that has it.
PAIR_PATCH = """\
---
apiVersion: v1alpha1
kind: DiscoveryServiceConfig
name: default
endpoint: http://{control_plane}:3000/
---
apiVersion: v1alpha1
kind: LinkConfig
name: {cable}
addresses:
  - address: {address}/24
routes:
  - gateway: 10.0.3.1
---
apiVersion: v1alpha1
kind: KubeNodeConfig
nodeIP:
  validSubnets: [10.0.3.0/24]
"""
CONTROL_PLANE_PATCH = """\
---
cluster:
  etcd:
    advertisedSubnets: [10.0.3.0/24]
---
apiVersion: v1alpha1
kind: KubeStaticPodConfig
name: discovery
pod:
  apiVersion: v1
  kind: Pod
  metadata:
    name: discovery
    namespace: kube-system
  spec:
    hostNetwork: true
    containers:
      - name: discovery
        image: {discovery}
        args: ["--addr={control_plane}:3000", "--landing-addr=", "--metrics-addr=", "--snapshots-enabled=false"]
"""
# PID 1 that handles no signal: the kernel drops SIGTERM, so only the end of the grace period stops it. The pods wait for
# a node with their label, which `pod` sets.
POD_MANIFEST = """\
---
apiVersion: v1alpha1
kind: KubeInlineManifestConfig
name: talos-vm-{name}
manifest: |
  apiVersion: apps/v1
  kind: Deployment
  metadata:
    name: {name}
    namespace: default
  spec:
    selector:
      matchLabels: {{app: {name}}}
    template:
      metadata:
        labels: {{app: {name}}}
      spec:
        nodeSelector: {{{label}: {name}}}
        terminationGracePeriodSeconds: 60
        containers:
          - name: sleeper
            image: {image}
            command: [sleep, "1000000"]
"""
BUDGET = """\
  ---
  apiVersion: policy/v1
  kind: PodDisruptionBudget
  metadata:
    name: {name}
    namespace: default
  spec:
    minAvailable: 1
    selector:
      matchLabels: {{app: {name}}}
"""


def fail(text):
    raise SystemExit(f"talos_vm: {text}")


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def cache_directory():
    return pathlib.Path(os.environ.get("XDG_CACHE_HOME") or pathlib.Path.home() / ".cache") / "talos-kmp-vm" / TALOS


def fetch(name):
    """A release file, checked against its pin, from the cache or the release."""
    cache = cache_directory()
    cache.mkdir(parents=True, exist_ok=True)
    path = cache / name
    if not path.exists() or sha256(path) != PINS[name]:
        print(f"fetching {name}")
        part = path.with_suffix(".part")
        try:
            with urllib.request.urlopen(RELEASE + name, timeout=DOWNLOAD_TIMEOUT) as answer, open(part, "wb") as out:
                shutil.copyfileobj(answer, out)
        except OSError as e:
            part.unlink(missing_ok=True)
            fail(f"{name} could not be fetched: {e}")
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


def forget_downloads():
    """Deletes the files fetch() keeps, by name, and their directories when nothing else is in them."""
    cache = cache_directory()
    for name in PINS:
        (cache / name).unlink(missing_ok=True)
    for directory in (cache, cache.parent):
        try:
            directory.rmdir()
        except OSError:
            return


def public_address(host):
    """
    An address of [host] to connect to. Every address it has must be public, or there is none. IPv4 only: an IPv6 address
    may stand for an IPv4 one (NAT64), which may be a private one.
    """
    found = [info[4][0] for info in socket.getaddrinfo(host, 443, socket.AF_INET, socket.SOCK_STREAM)]
    if not found or any(not ipaddress.IPv4Address(a).is_global or ipaddress.IPv4Address(a).is_multicast for a in found):
        raise ValueError(f"{host} is not public")
    return found[0]


def proxy(guest):
    """
    The machine's one way out while it is set up. QEMU starts one of these for each connection to PROXY, with the connection
    as its standard input and output: nothing listens on this computer. It takes CONNECT to port 443 of a public address,
    and connects to the very address it checked.
    """
    guest.settimeout(30)
    head = b""
    while b"\r\n\r\n" not in head:
        more = guest.recv(4096)
        if not more or len(head) > 16384:
            return
        head += more
    head, rest = head.split(b"\r\n\r\n", 1)
    asked = re.fullmatch(rb"CONNECT ([A-Za-z0-9.-]{1,253}):443 HTTP/1\.[01]", head.split(b"\r\n")[0])
    try:
        if not asked:
            raise ValueError("not CONNECT to port 443")
        far = socket.create_connection((public_address(asked[1].decode()), 443), timeout=30)
    except (OSError, ValueError):
        guest.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
        return
    with far:
        guest.sendall(b"HTTP/1.1 200 Connection established\r\n\r\n")
        far.sendall(rest)
        for side in (guest, far):
            side.settimeout(300)
        while True:
            ready, _, _ = select.select([guest, far], [], [], 300)
            if not ready:
                return
            for side in ready:
                data = side.recv(65536)
                if not data:
                    return
                (far if side is guest else guest).sendall(data)


class Vm:
    """The machine whose files are in [directory]; with a worker, the control plane node of the two."""

    static_pods = 3
    node = "127.0.0.1"  # how apid on the forwarded port is asked for this machine: its own loopback

    def __init__(self, directory):
        self.dir = pathlib.Path(directory).absolute()
        self.home = self.dir  # where the talosconfigs and this script's copy are
        self.state_file = self.dir / "vm.json"
        self.state = json.loads(self.state_file.read_text()) if self.state_file.exists() else None
        self.worker = Worker(self) if isinstance(self.state, dict) and self.state.get("pair") else None

    def machines(self):
        return [self, self.worker] if self.worker else [self]

    def need(self):
        # It is what may be deleted: a directory itself, not a link to one, with the name only this script gives a machine.
        name = self.state.get("hostname") if isinstance(self.state, dict) else None
        if self.dir.is_symlink() or not (isinstance(name, str) and re.fullmatch(r"w1-[0-9a-f]{12}", name)):
            fail(f"{self.dir} is not a directory of this script")
        if self.state.get("worker"):
            fail(f"{self.dir} is the worker's part of {self.dir.parent}, which is the one to name")

    def save(self):
        self.state_file.write_text(json.dumps(self.state))

    def log(self, text):
        with open(self.dir / "timeline.log", "a") as f:
            f.write(f"{datetime.datetime.now().astimezone().isoformat(timespec='milliseconds')} {text}\n")

    def talosctl(self, *args, config="talosconfig", timeout=60, node=True):
        # A home of its own and both variables set: nothing of the user's is read or written.
        env = {"PATH": os.environ["PATH"], "HOME": str(self.home), "KUBECONFIG": str(self.home / "kubeconfig"),
               "TALOSCONFIG": str(self.home / config)}
        command = [self.state["talosctl"], *args]
        if node:
            # Without a certificate, in maintenance mode, the node is dialled itself.
            alone = "--insecure" in args
            here = f"127.0.0.1:{self.state['port'] if alone else self.apid_port()}"
            command += ["--talosconfig", str(self.home / config), "-e", here, "-n", here if alone else self.node]
        return subprocess.run(command, env=env, capture_output=True, text=True, timeout=timeout)

    def apid_port(self):
        return self.state["port"]

    # --- QEMU

    def networks(self, cut_off):
        """QEMU's options for the machine's networks. The guards of the tests know them by heart."""
        net = f"user,id=n0,ipv6=off,hostfwd=tcp:127.0.0.1:{self.state['port']}-:50000,restrict=on"
        if not cut_off:
            net += self.way_out(PROXY)
        options = ["-netdev", net, "-device", "virtio-net-pci,netdev=n0"]
        return options + self.cable("control-plane", "worker", "02") if self.worker else options

    def way_out(self, proxy):
        return f",guestfwd=tcp:{proxy}-cmd:{sys.executable} -I {self.home / 'talos_vm.py'} proxy"

    def cable(self, mine, other, mac):
        """The end of the cable this machine holds. Both ends are sockets in DIR, so either machine may come and go."""
        ends = f"local.type=unix,local.path={self.home / mine}.sock,remote.type=unix,remote.path={self.home / other}.sock"
        return ["-netdev", f"dgram,id=n1,{ends}", "-device", f"virtio-net-pci,netdev=n1,mac=52:54:00:00:03:{mac},addr=0x8"]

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
        (self.home / "run.properties").unlink(missing_ok=True)
        # A pair has no more than one machine's limits allow.
        pair = self.home != self.dir or self.worker
        unit = f"{self.state['hostname']}-{secrets.token_hex(3)}"
        scope = [
            "systemd-run", "--user", "--scope", "--quiet", "--collect", f"--unit={unit}",
            "-p", f"CPUQuota={150 if pair else 200}%", "-p", f"MemoryHigh={3 if pair else 4}G", "-p", "IOWeight=10",
            "-p", f"RuntimeMaxSec={LIFETIME}",
            "nice", "-n", "10",
        ]
        command = [
            "qemu-system-x86_64", "-name", self.state["hostname"], "-machine", "q35,accel=kvm", "-cpu", "host",
            "-smp", "2", "-m", "2048" if pair else "3072", "-smbios", f"type=1,uuid={self.state['uuid']}",
            "-drive", f"file={self.dir / 'disk.qcow2'},if=virtio,format=qcow2,discard=unmap",
            *self.networks(cut_off), "-device", "virtio-rng-pci",
            "-display", "none", "-serial", "none", "-monitor", "none",
            "-qmp", f"unix:{self.dir / 'qmp.sock'},server=on,wait=off",
            "-pidfile", str(self.dir / "qemu.pid"), "-daemonize",
        ]
        done = subprocess.run(scope + command, capture_output=True, text=True)
        if done.returncode or not self.pid():
            fail(f"QEMU did not start: {done.stderr.strip()}")
        self.state["command"] = command
        self.log(f"host: power on, {'cut off from every network' if cut_off else 'with the proxy for the images'}")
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

    def stop_watcher(self):
        """Ends the process that writes the timeline, only if it is this machine's, so that nothing writes into DIR."""
        pid = self.state.get("watcher")
        for _ in range(50):
            try:
                command = pathlib.Path(f"/proc/{pid}/cmdline").read_bytes().split(b"\0")
                if [b"watch", str(self.dir).encode()] != command[-3:-1]:
                    return
                os.kill(pid, signal.SIGTERM)
            except (OSError, TypeError):
                return
            time.sleep(0.1)
        fail("the timeline's process does not end")

    # --- what the commands do

    def create(self, pair=False):
        if self.dir.exists():
            fail(f"{self.dir} exists")
        # They go into QEMU's options, the run file and the proxy's command as they are.
        if not re.fullmatch(r"[A-Za-z0-9._/+@-]+", f"{self.dir}{sys.executable}"):
            fail(f"{self.dir} or {sys.executable} has a character QEMU's options cannot take")
        if platform.system() != "Linux" or platform.machine() != "x86_64":
            fail(f"it needs Linux on x86_64, this is {platform.system()} on {platform.machine()}")
        if pair and len(f"{self.dir}/control-plane.sock") > 107:
            fail(f"{self.dir} is too long a path for a unix socket")
        for tool in ("qemu-system-x86_64", "qemu-img", "zstd", "systemd-run"):
            if not shutil.which(tool):
                fail(f"{tool} is missing")
        if not os.access("/dev/kvm", os.R_OK | os.W_OK):
            fail("/dev/kvm cannot be used")
        talosctl, image = fetch("talosctl-linux-amd64"), fetch("metal-amd64.raw.zst")
        self.dir.mkdir(mode=0o700, parents=True)
        try:
            self.make(talosctl, image, pair)
        except BaseException as e:
            # Also for Ctrl+C, SIGTERM and SIGHUP, which main turns into an exit.
            print(f"talos_vm: the create did not finish ({type(e).__name__}: {e})", file=sys.stderr)
            try:
                self.remove()
            except BaseException as left:
                print(f"talos_vm: it could not be destroyed ({left}). {self.dir} may still hold its disk and KEYS: destroy it",
                      file=sys.stderr)
            else:
                print("talos_vm: the machine, its disk and its keys are destroyed", file=sys.stderr)
            raise

    def make(self, talosctl, image, pair=False):
        hostname = f"w1-{secrets.token_hex(6)}"
        self.state = {"hostname": hostname, "uuid": str(uuid.uuid4()), "port": free_port(), "talosctl": str(talosctl), "pair": pair}
        self.save()
        # A copy, for the timer and the proxy: the checkout may be gone or changed by then.
        shutil.copyfile(__file__, self.dir / "talos_vm.py")
        self.set_timer()
        if pair:
            self.worker = Worker(self)
            self.worker.dir.mkdir(mode=0o700)
            self.worker.state = {"hostname": f"w1-{secrets.token_hex(6)}", "uuid": str(uuid.uuid4()), "port": free_port(),
                                 "talosctl": str(talosctl), "worker": True}
            self.worker.save()
        raw = self.dir / "disk.raw"
        subprocess.run(["zstd", "-dq", "--sparse", str(image), "-o", str(raw)], check=True)
        for vm in self.machines():
            subprocess.run(["qemu-img", "convert", "-O", "qcow2", str(raw), str(vm.dir / "disk.qcow2")], check=True)
            subprocess.run(["qemu-img", "resize", "-q", str(vm.dir / "disk.qcow2"), "12G"], check=True)
        raw.unlink()
        self.gen_config()

        self.boot(cut_off=False)
        self.apply()
        self.until("etcd's bootstrap", 400, lambda: self.talosctl("bootstrap").returncode == 0)
        self.wait_alone(600)
        self.until("the Kubernetes pods", 600, self.pods_run)
        if pair:
            self.worker.boot(cut_off=False)
            self.worker.apply()
            self.wait(600)
            self.until("the worker's pods", 600, self.worker.pods_run)
            self.until("the image of the pods that stop slowly", 300,
                       lambda: self.worker.talosctl("image", "pull", "--namespace", "cri", SLEEPER, timeout=290).returncode == 0)
        # Off and on again, without a network this time. QEMU is told, not Talos: the first write is the test's.
        for vm in reversed(self.machines()):
            vm.log("host: ACPI power button, to boot again cut off")
            vm.qmp("system_powerdown")
            vm.until("the power-off", 400, lambda: vm.pid() is None)
        for vm in self.machines():
            vm.boot(cut_off=True)
        self.wait(600)
        self.until("etcd", 300, lambda: self.talosctl("etcd", "status").returncode == 0)
        if pair:
            self.until("both machines in discovery", 300, self.know_each_other)
        for role in ("reader", "operator"):
            made = self.talosctl("config", "new", str(self.dir / role), "--roles", f"os:{role}")
            if made.returncode:
                fail(f"no {role} talosconfig: {made.stderr.strip()}")
        self.name_contexts()
        self.write_run()
        print(f"{hostname} runs on 127.0.0.1:{self.state['port']}, see {self.dir / 'run.properties'}")
        if pair:
            print(f"{self.worker.state['hostname']}, its worker, is {WORKER} behind it")

    def gen_config(self):
        hostname = self.state["hostname"]
        address = CONTROL_PLANE if self.worker else GUEST
        patch = PATCH.format(hostname=hostname, guest=GUEST, link=LINK, proxy=PROXY)
        arguments = ["--additional-sans", "127.0.0.1", "--output-types", "controlplane,talosconfig"]
        if self.worker:
            # The route of the cable, not that of the user network: one default route, the same on both.
            patch = patch.replace("routes:\n  - gateway: 10.0.2.2\n", "")
            patch = patch.replace("10.96.0.0/12", "10.0.3.0/24,10.96.0.0/12")
            patch += PAIR_PATCH.format(control_plane=CONTROL_PLANE, cable=CABLE, address=CONTROL_PLANE)
            patch += CONTROL_PLANE_PATCH.format(discovery=DISCOVERY, control_plane=CONTROL_PLANE)
            for name in PODS:
                patch += POD_MANIFEST.format(name=name, label=POD_LABEL, image=SLEEPER)
            patch += BUDGET.format(name="guarded")
            theirs = PATCH.format(hostname=self.worker.state["hostname"], guest=WORKER_GUEST, link=LINK, proxy=WORKER_PROXY)
            theirs = theirs.replace("routes:\n  - gateway: 10.0.2.2\n", "").replace("10.96.0.0/12", "10.0.3.0/24,10.96.0.0/12")
            (self.dir / "worker.yaml").write_text(theirs + PAIR_PATCH.format(control_plane=CONTROL_PLANE, cable=CABLE, address=WORKER))
            arguments = ["--additional-sans", f"127.0.0.1,{EMULATOR_HOST}", "--output-types", "controlplane,worker,talosconfig",
                         "--config-patch-worker", f"@{self.dir / 'worker.yaml'}"]
        (self.dir / "patch.yaml").write_text(patch)
        made = self.talosctl("gen", "config", hostname, f"https://{address}:6443", "--with-docs=false", "--with-examples=false",
                             "--config-patch-control-plane", f"@{self.dir / 'patch.yaml'}", *arguments,
                             "-o", str(self.dir / "config"), node=False)
        if made.returncode:
            fail(f"no config: {made.stderr.strip()}")
        (self.dir / "config" / "talosconfig").rename(self.dir / "talosconfig")

    def apply(self):
        """Gives the machine, in maintenance mode, its config."""
        self.until("maintenance mode", 180, lambda: "maintenance" in self.talosctl("get", "machinestatus", "--insecure", timeout=10).stdout)
        self.until("the config", 60, lambda: self.talosctl("apply-config", "--insecure", "-f", str(self.config_file())).returncode == 0)

    def config_file(self):
        return self.dir / "config" / "controlplane.yaml"

    def know_each_other(self):
        """Each machine lists both in discovery, and the worker under its address on the cable alone."""
        for vm in self.machines():
            done = vm.talosctl("get", "members", "-o", "json", timeout=10)
            addresses = {m["spec"]["hostname"]: m["spec"]["addresses"] for m in documents(done.stdout)}
            if set(addresses) != {v.state["hostname"] for v in self.machines()} or addresses[self.worker.state["hostname"]] != [WORKER]:
                return False
        return True

    def pod(self, which):
        """Labels the worker, which Talos does without a reboot, so that the pod [which] runs on it, or neither."""
        if not self.worker or which not in (*PODS, "none"):
            fail("pod needs a worker and one of: " + ", ".join((*PODS, "none")))
        patch = {"apiVersion": "v1alpha1", "kind": "KubeNodeConfig", "labels": {POD_LABEL: which}}
        done = self.worker.talosctl("patch", "mc", "--mode", "no-reboot", "--patch", json.dumps(patch))
        if done.returncode:
            fail(f"the worker's label could not be set: {done.stderr.strip()}")
        if which != "none":
            self.until(f"the pod {which}", 300, lambda: re.search(
                rf"default/{which}-\S*:sleeper\S*\s.*CONTAINER_RUNNING", self.worker.talosctl("containers", "-k", timeout=20).stdout))

    def calm(self):
        """
        Restarts the controller manager. A reboot fails the worker's network pod, and the DaemonSet controller puts a new one
        in its place after a wait that doubles with each failure, up to 15 minutes; the worker is not ready until then. The
        controller keeps the count in memory.
        """
        if not self.worker:
            fail("calm needs a worker")
        name = re.compile(r"kube-system/\S*:kube-controller-manager:(\S+)")

        def runs():
            return re.search(name.pattern + r"\s.*CONTAINER_RUNNING", self.talosctl("containers", "-k", timeout=20).stdout)
        before = self.until("controller manager", 60, runs)
        done = self.talosctl("restart", "-k", before[0].split()[0])
        if done.returncode:
            fail(f"the controller manager could not be restarted: {done.stderr.strip()}")
        # Restarted often, the kubelet makes it wait too, 5 minutes at most.
        self.until("new controller manager", 360, lambda: (now := runs()) and now[1] != before[1])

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
        lines = "".join(f"worker.{line}\n" for line in self.worker.run_lines()) if self.worker else ""
        part = self.dir / "run.part"
        part.write_text(f"hostname={self.state['hostname']}\nuuid={self.state['uuid']}\ncaSha256={fingerprint}\n"
                        f"port={self.state['port']}\nguestAddress={GUEST}\ntalos={TALOS}\nrestrict=on\npid={self.pid()}\n"
                        "command=" + "\t".join(self.state["command"]) + "\n" + lines)
        part.rename(self.dir / "run.properties")

    def machine_status(self):
        done = self.talosctl("get", "machinestatus", "-o", "json", timeout=10)
        return json.loads(done.stdout)["spec"] if done.returncode == 0 else None

    def wait(self, seconds):
        for vm in self.machines():
            vm.wait_alone(seconds)

    def wait_alone(self, seconds):
        def ready():
            status = self.machine_status()
            # Talos says ready for some seconds before it knows its static pods, so those are asked as well.
            pods = self.talosctl("get", "staticpodstatus", timeout=10).stdout.split().count("True")
            return status and status["stage"] == "running" and status["status"]["ready"] and pods == self.static_pods + bool(self.worker)
        self.until("running and ready", seconds, ready)

    containers = (("coredns", "coredns"), ("kube-flannel", "kube-flannel"), ("kube-proxy", "kube-proxy"),
                  ("kube-apiserver", "kube-apiserver"))

    def pods_run(self):
        done = self.talosctl("get", "staticpodstatus", "-o", "json", timeout=20)
        containers = self.talosctl("containers", "-k", timeout=20).stdout
        return done.returncode == 0 and all(
            re.search(rf"kube-system/{pod}\S*:{name}\S*\s.*CONTAINER_RUNNING", containers)
            for pod, name in self.containers)

    def until(self, what, seconds, test):
        print(f"waiting for {what}", flush=True)
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            try:
                if found := test():
                    return found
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

    def timer(self):
        return f"{self.state['hostname']}-end"

    def set_timer(self):
        """Destroys the machine when its time is up, also when it is off by then. Before there is any key."""
        done = subprocess.run(["systemd-run", "--user", "--quiet", "--collect", f"--unit={self.timer()}", f"--on-active={LIFETIME}",
                               sys.executable, "-B", str(self.dir / "talos_vm.py"), "expire", str(self.dir), self.state["hostname"]],
                              capture_output=True, text=True)
        if done.returncode:
            fail(f"no timer to end it: {done.stderr.strip()}")

    def remove(self):
        """
        Stops what runs and deletes DIR. Each step is tried whatever became of the one before. When a process does not end,
        everything goes but what another destroy needs to find it, the timer stays, and it fails with what is left.
        """
        left = []
        for vm in self.machines() if self.state is not None else []:
            for step in (vm.stop, vm.stop_watcher) if vm.state is not None else ():
                try:
                    step()
                except (SystemExit, OSError, subprocess.SubprocessError) as e:
                    left.append(f"{vm.state['hostname']}: {str(e).removeprefix('talos_vm: ')}")
        if not left:
            if self.state is not None:
                subprocess.run(["systemctl", "--user", "stop", f"{self.timer()}.timer"], capture_output=True)
            shutil.rmtree(self.dir)
            return
        # The disks hold keys too. Of a machine that still runs, QEMU keeps the space until it ends.
        for path in [*self.dir.iterdir(), *(self.worker.dir.iterdir() if self.worker else ())]:
            if path.name in ("vm.json", "qemu.pid", "talos_vm.py", "worker"):
                continue
            try:
                if path.is_dir() and not path.is_symlink():
                    shutil.rmtree(path)
                else:
                    path.unlink(missing_ok=True)
            except OSError as e:
                left.append(f"{path}: {e}")
        fail(f"not all of it is gone: {'; '.join(left)}. The files with keys are deleted but for those named; destroy {self.dir} again")

    def destroy(self):
        self.need()
        self.remove()
        print(f"{self.state['hostname']} is gone")

    def expire(self, hostname):
        """The timer's destroy: only of the machine it was set for, not of a later one in the same DIR."""
        if self.state is not None and self.state["hostname"] == hostname:
            self.destroy()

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


class Worker(Vm):
    """The second machine of a pair: its files are in DIR/worker, and it is reached through the control plane node."""

    static_pods = 0
    node = WORKER
    containers = (("kube-flannel", "kube-flannel"), ("kube-proxy", "kube-proxy"))

    def __init__(self, control_plane):
        super().__init__(control_plane.dir / "worker")
        self.control_plane = control_plane
        self.home = control_plane.dir

    def apid_port(self):
        return self.control_plane.state["port"]

    def networks(self, cut_off):
        cable = self.cable("worker", "control-plane", "03")
        if cut_off:
            return cable
        net = f"user,id=n0,ipv6=off,net=10.0.4.0/24,hostfwd=tcp:127.0.0.1:{self.state['port']}-:50000,restrict=on"
        return ["-netdev", net + self.way_out(WORKER_PROXY), "-device", "virtio-net-pci,netdev=n0"] + cable

    def config_file(self):
        return self.home / "config" / "worker.yaml"

    def run_lines(self):
        return [f"hostname={self.state['hostname']}", f"uuid={self.state['uuid']}", f"address={WORKER}", f"pid={self.pid()}",
                "command=" + "\t".join(self.state["command"])]


def documents(text):
    """The JSON documents `talosctl -o json` writes one after the other."""
    decoder, found, at = json.JSONDecoder(), [], 0
    while text[at:].strip():
        at += len(text[at:]) - len(text[at:].lstrip())
        document, at = decoder.raw_decode(text, at)
        found.append(document)
    return found


def main(arguments):
    if sys.version_info < (3, 11):
        fail("it needs Python 3.11 or newer")
    if arguments == ["proxy"]:
        return proxy(socket.socket(fileno=os.dup(0)))
    command, rest = (arguments or [""])[0], arguments[1:]
    cache = command == "destroy" and "--cache" in rest
    if cache:
        rest.remove("--cache")
    pair = command == "create" and "--worker" in rest
    if pair:
        rest.remove("--worker")
    if command not in ("create", "start", "wait", "status", "destroy", "watch", "expire", "pod", "calm") or \
            len(rest) != 1 + (command in ("expire", "pod")):
        fail(__doc__)
    # An exit, so that a create cleans up: also when its terminal closes.
    for sig in (signal.SIGTERM, signal.SIGHUP):
        # A command started with nohup stays without it.
        if signal.getsignal(sig) is not signal.SIG_IGN:
            signal.signal(sig, lambda number, _: sys.exit(f"talos_vm: ended by {signal.Signals(number).name}"))
    path = pathlib.Path(rest[0]).absolute()
    # A worker's directory is no DIR of its own, see need(). Only its timeline's process is told it.
    if command == "watch" and path.name == "worker" and Vm(path.parent).worker:
        return Vm(path.parent).worker.watch()
    vm = Vm(path)
    if command == "create":
        return vm.create(pair)
    if command == "expire":
        return vm.expire(rest[1])
    vm.need()
    if command == "start":
        off = [machine for machine in vm.machines() if not machine.pid()]
        if not off:
            fail("it runs already")
        for machine in off:
            machine.boot(cut_off=True)
        vm.write_run()
    elif command == "pod":
        vm.pod(rest[1])
    elif command == "calm":
        vm.calm()
    elif command == "wait":
        vm.wait(600)
    elif command == "status":
        for machine in vm.machines():
            try:
                answer = machine.machine_status() if machine.pid() else None
            except subprocess.TimeoutExpired:
                answer = None
            print(f"{machine.state['hostname']}: {'QEMU runs' if machine.pid() else 'off'}, {answer or 'no answer'}")
    elif command == "destroy":
        vm.destroy()
        if cache:
            forget_downloads()
    else:
        vm.watch()


if __name__ == "__main__":
    main(sys.argv[1:])
