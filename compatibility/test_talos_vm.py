"""Self-test of talos_vm.py without a machine: python3 -B -m unittest discover -s compatibility. No QEMU, no network."""

import base64
import contextlib
import io
import json
import os
import pathlib
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

import talos_vm

# Stands in for QEMU: a process whose command line has the UUID, as the script looks for it, and a monitor's socket.
FAKE_QEMU = """
import os, socket, sys, time
server = socket.socket(socket.AF_UNIX)
server.bind(sys.argv[1] + "/qmp.sock")
server.listen()
open(sys.argv[1] + "/pid.part", "w").write(str(os.getpid()))
os.rename(sys.argv[1] + "/pid.part", sys.argv[1] + "/qemu.pid")
peer, _ = server.accept()
time.sleep(60)
"""


class TalosVmTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.base = pathlib.Path(temporary.name)
        self.dir = self.base / "vm"
        self.errors = io.StringIO()
        # remove() stops the timer, which no test here sets.
        self.enterContext(mock.patch.object(talos_vm.Vm, "timer", lambda vm: "talos-vm-test-none"))
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(contextlib.redirect_stderr(self.errors))

    def made(self, hostname="w1-000000000001"):
        self.dir.mkdir()
        talosctl = self.base / "talosctl"
        talosctl.write_text("#!/bin/sh\necho 00000000-boot\n")
        talosctl.chmod(0o755)
        state = {"hostname": hostname, "uuid": "1aeb7f35-4eb7-4fcb-9768-b2b3bb2234f6", "port": 1, "talosctl": str(talosctl)}
        (self.dir / "vm.json").write_text(json.dumps(state))
        (self.dir / "talosconfig").write_text("a key")
        return state

    def create(self, make):
        tools = mock.patch.object(talos_vm.shutil, "which", lambda tool: tool)
        kvm = mock.patch.object(talos_vm.os, "access", lambda *_: True)
        with tools, kvm, mock.patch.object(talos_vm, "fetch", lambda name: self.base / name), \
                mock.patch.object(talos_vm.Vm, "make", make), \
                mock.patch.object(talos_vm.subprocess, "run", lambda *a, **k: subprocess.CompletedProcess(a, 0, "", "")):
            talos_vm.Vm(self.dir).create()

    @unittest.skipUnless(sys.platform == "linux", "needs /proc")
    def test_a_create_that_fails_leaves_no_machine_and_no_key(self):
        for failure in (SystemExit("no etcd"), KeyboardInterrupt(), OSError("disk full")):
            def make(vm, *_):
                vm.state = {"hostname": "w1-000000000001", "uuid": "x", "port": 1}
                vm.save()
                (vm.dir / "config").mkdir()
                (vm.dir / "config" / "controlplane.yaml").write_text("a key")
                raise failure
            with self.subTest(failure=failure), mock.patch.object(talos_vm.platform, "machine", lambda: "x86_64"):
                with self.assertRaises(type(failure)):
                    self.create(make)
                self.assertFalse(self.dir.exists())
                self.assertIn("its disk and its keys are destroyed", self.errors.getvalue())

    def test_a_directory_that_exists_is_left_alone(self):
        self.dir.mkdir()
        (self.dir / "mine").write_text("x")
        with self.assertRaisesRegex(SystemExit, "exists"):
            self.create(lambda *_: None)
        self.assertTrue((self.dir / "mine").exists())

    def test_another_computer_or_python_is_refused_before_anything_is_made(self):
        with mock.patch.object(talos_vm.platform, "machine", lambda: "aarch64"), self.assertRaisesRegex(SystemExit, "x86_64"):
            self.create(lambda *_: None)
        with mock.patch.object(talos_vm.sys, "version_info", (3, 10)), self.assertRaisesRegex(SystemExit, "3.11"):
            talos_vm.main(["status", str(self.dir)])
        self.assertFalse(self.dir.exists())

    def test_only_a_directory_of_this_script_is_worked_on(self):
        self.made()
        talos_vm.Vm(self.dir).need()
        link = self.base / "link"
        link.symlink_to(self.dir)
        others = [link, self.base]
        for number, state in enumerate(({}, [], {"hostname": "talos-cp-1"}, {"hostname": "w1-000000000001x"}, {"hostname": 1})):
            other = self.base / f"other{number}"
            other.mkdir()
            (other / "vm.json").write_text(json.dumps(state))
            others.append(other)
        for other in others:
            with self.subTest(other.name), self.assertRaises(SystemExit):
                talos_vm.Vm(other).need()

    @unittest.skipUnless(sys.platform == "linux", "needs /proc")
    def test_the_timer_ends_its_own_machine_only(self):
        self.made()
        talos_vm.Vm(self.dir).expire("w1-000000000002")
        self.assertTrue((self.dir / "talosconfig").exists())
        with mock.patch.object(talos_vm.subprocess, "run"):
            talos_vm.Vm(self.dir).expire("w1-000000000001")
        self.assertFalse(self.dir.exists())

    @unittest.skipUnless(sys.platform == "linux", "needs /proc")
    def test_destroy_ends_the_machine_and_the_timelines_process_before_it_deletes(self):
        for _ in range(5):
            state = self.made()
            qemu = subprocess.Popen([sys.executable, "-c", FAKE_QEMU, str(self.dir), f"uuid={state['uuid']}"])
            threading.Thread(target=qemu.wait, daemon=True).start()
            while not (self.dir / "qemu.pid").exists():
                time.sleep(0.01)
            watcher = subprocess.Popen([sys.executable, "-B", talos_vm.__file__, "watch", str(self.dir)], stderr=subprocess.DEVNULL)
            threading.Thread(target=watcher.wait, daemon=True).start()
            vm = talos_vm.Vm(self.dir)
            vm.state["watcher"] = watcher.pid
            while not (self.dir / "timeline.log").exists():
                time.sleep(0.01)
            with mock.patch.object(talos_vm.subprocess, "run"):
                vm.destroy()
            self.assertFalse(self.dir.exists())
            self.assertIsNotNone(watcher.wait(5))
            self.assertIsNotNone(qemu.wait(5))

    def pair(self):
        """The files of a control plane node and its worker, with nothing running."""
        state = self.made()
        (self.dir / "vm.json").write_text(json.dumps({**state, "pair": True}))
        (self.dir / "worker").mkdir()
        theirs = {**state, "hostname": "w1-000000000002", "uuid": "5d1c8a52-9f0e-4b7a-8c3d-0a1b2c3d4e5f", "port": 2, "worker": True}
        (self.dir / "worker" / "vm.json").write_text(json.dumps(theirs))
        return talos_vm.Vm(self.dir)

    def netdevs(self, vm, cut_off):
        options = vm.networks(cut_off)
        return [value for option, value in zip(options, options[1:]) if option == "-netdev"]

    def test_two_machines_that_are_cut_off_have_their_cable_and_one_port_on_the_loopback(self):
        vm = self.pair()
        mine, other = f"{self.dir}/control-plane.sock", f"{self.dir}/worker.sock"
        self.assertEqual(["user,id=n0,ipv6=off,hostfwd=tcp:127.0.0.1:1-:50000,restrict=on",
                          f"dgram,id=n1,local.type=unix,local.path={mine},remote.type=unix,remote.path={other}"],
                         self.netdevs(vm, cut_off=True))
        self.assertEqual([f"dgram,id=n1,local.type=unix,local.path={other},remote.type=unix,remote.path={mine}"],
                         self.netdevs(vm.worker, cut_off=True))
        for machine in vm.machines():
            setup = self.netdevs(machine, cut_off=False)
            self.assertIn("restrict=on", setup[0])
            self.assertIn("hostfwd=tcp:127.0.0.1:", setup[0])
            self.assertEqual(2, len(setup))
        macs = {option.split("mac=")[1].split(",")[0] for machine in vm.machines() for option in machine.networks(True) if "mac=" in option}
        self.assertEqual(2, len(macs), "each has its own address on the cable")

    def test_one_machine_has_no_cable(self):
        self.made()
        vm = talos_vm.Vm(self.dir)
        self.assertEqual([vm], vm.machines())
        self.assertEqual(["-netdev", "user,id=n0,ipv6=off,hostfwd=tcp:127.0.0.1:1-:50000,restrict=on",
                          "-device", "virtio-net-pci,netdev=n0"], vm.networks(cut_off=True))

    def test_the_worker_is_asked_through_the_control_plane_node(self):
        vm = self.pair()
        commands = []
        with mock.patch.object(talos_vm.subprocess, "run", lambda command, **_: commands.append(command)):
            vm.talosctl("version")
            vm.worker.talosctl("version")
            vm.worker.talosctl("get", "machinestatus", "--insecure")
        self.assertEqual([["-e", "127.0.0.1:1", "-n", "127.0.0.1"], ["-e", "127.0.0.1:1", "-n", talos_vm.WORKER],
                          ["-e", "127.0.0.1:2", "-n", "127.0.0.1:2"]], [command[-4:] for command in commands])

    def test_the_run_file_of_two_machines_names_both(self):
        vm = self.pair()
        ca = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
        (self.dir / "talosconfig").write_text(f"contexts:\n    x:\n        ca: {base64.b64encode(ca.encode()).decode()}\n")
        for number, machine in enumerate(vm.machines()):
            machine.state["command"] = ["qemu-system-x86_64", str(number)]
        with mock.patch.object(talos_vm.Vm, "pid", lambda machine: 7 if machine.worker else 8):
            vm.write_run()
        lines = (self.dir / "run.properties").read_text().splitlines()
        self.assertEqual(["worker.hostname=w1-000000000002", "worker.uuid=5d1c8a52-9f0e-4b7a-8c3d-0a1b2c3d4e5f", "worker.address=10.0.3.3",
                          "worker.pid=8", "worker.command=qemu-system-x86_64\t1"], lines[-5:])
        self.assertIn("pid=7", lines)
        self.assertIn("command=qemu-system-x86_64\t0", lines)

    def test_the_directory_of_a_worker_is_no_run_of_its_own(self):
        self.pair()
        for command in (["destroy"], ["start"], ["status"]):
            with self.subTest(command), mock.patch.object(talos_vm.Vm, "boot"), mock.patch.object(talos_vm.Vm, "remove") as remove, \
                    self.assertRaises(SystemExit):
                talos_vm.main([*command, str(self.dir / "worker")])
            remove.assert_not_called()

    @unittest.skipUnless(sys.platform == "linux", "needs /proc")
    def test_destroy_ends_both_machines(self):
        vm = self.pair()
        processes = []
        for machine in vm.machines():
            qemu = subprocess.Popen([sys.executable, "-c", FAKE_QEMU, str(machine.dir), f"uuid={machine.state['uuid']}"])
            threading.Thread(target=qemu.wait, daemon=True).start()
            processes.append(qemu)
            while not (machine.dir / "qemu.pid").exists():
                time.sleep(0.01)
        with mock.patch.object(talos_vm.subprocess, "run"):
            vm.destroy()
        self.assertFalse(self.dir.exists())
        for qemu in processes:
            self.assertIsNotNone(qemu.wait(5))

    def test_a_machine_that_does_not_end_keeps_neither_the_other_one_nor_the_keys(self):
        for stuck in ("", "worker"):
            with self.subTest(stuck or "the control plane node"):
                vm = self.pair()
                files = ["talosconfig", "operator", "reader", "worker.yaml", "disk.qcow2", "worker/disk.qcow2", "config/controlplane.yaml"]
                (self.dir / "config").mkdir()
                for name in files:
                    (self.dir / name).write_text("KEY")
                tried, systemctl = [], []

                def stop(machine):
                    tried.append(machine.dir.name)
                    if machine.dir == self.dir / stuck:
                        talos_vm.fail("QEMU does not end")
                with mock.patch.object(talos_vm.Vm, "stop", stop), \
                        mock.patch.object(talos_vm.subprocess, "run", lambda command, **_: systemctl.append(command)), \
                        self.assertRaisesRegex(SystemExit, "not all of it is gone: w1-00000000000[12]: QEMU does not end"):
                    vm.destroy()
                self.assertEqual([self.dir.name, "worker"], tried, "both are tried")
                self.assertEqual([], systemctl, "the timer stays")
                self.assertEqual([], [name for name in files if (self.dir / name).exists()])
                # What is left is enough for another destroy, which finds both again.
                with mock.patch.object(talos_vm.subprocess, "run"), contextlib.redirect_stdout(io.StringIO()):
                    talos_vm.Vm(self.dir).destroy()
                self.assertFalse(self.dir.exists())

    @unittest.skipUnless(sys.platform == "linux", "needs signals")
    def test_a_closed_terminal_ends_it_as_sigterm_does(self):
        code = ("import sys, talos_vm, time\n"
                "talos_vm.Vm.wait = lambda *_: (print('waits', flush=True), time.sleep(60))\n"
                "try:\n    talos_vm.main(['wait', sys.argv[1]])\nexcept SystemExit as e:\n    print('cleans up:', e, flush=True)\n")
        self.made()
        for sig in (signal.SIGTERM, signal.SIGHUP):
            with self.subTest(sig.name):
                process = subprocess.Popen([sys.executable, "-B", "-c", code, str(self.dir)], stdout=subprocess.PIPE, text=True,
                                           cwd=pathlib.Path(talos_vm.__file__).parent)
                self.assertEqual("waits\n", process.stdout.readline())
                process.send_signal(sig)
                self.assertEqual(f"cleans up: talos_vm: ended by {sig.name}\n", process.communicate(timeout=10)[0])

    def test_a_slow_pod_needs_a_worker_and_a_known_name(self):
        self.made()
        with self.assertRaisesRegex(SystemExit, "needs a worker"):
            talos_vm.Vm(self.dir).pod("slow")

    def test_calm_restarts_the_controller_manager_of_the_run_and_waits_for_the_new_one(self):
        vm = self.pair()
        line = "127.0.0.1 k8s.io └─ kube-system/kube-controller-manager-w1-000000000001:kube-controller-manager:{} image 12 CONTAINER_{}"
        shown = [line.format("aaa", "RUNNING")]
        calls = []

        def run(command, **_):
            calls.append(command)
            if "restart" in command:
                shown[:] = [line.format("aaa", "EXITED"), line.format("bbb", "RUNNING")]
            return subprocess.CompletedProcess(command, 0, "\n".join(shown), "")
        with mock.patch.object(talos_vm.subprocess, "run", run), contextlib.redirect_stdout(io.StringIO()):
            vm.calm()
        restarts = [command for command in calls if "restart" in command]
        self.assertEqual([["restart", "-k", "kube-system/kube-controller-manager-w1-000000000001:kube-controller-manager:aaa"]],
                         [[argument for argument in command if argument in ("restart", "-k") or argument.startswith("kube-system")]
                          for command in restarts])
        self.assertIn("127.0.0.1:1", restarts[0])

    def test_the_images_of_two_machines_are_named_by_digest(self):
        for image in (talos_vm.DISCOVERY, talos_vm.SLEEPER):
            self.assertRegex(image, r"@sha256:[0-9a-f]{64}$")

    def test_only_the_downloads_go_with_the_cache(self):
        with mock.patch.dict(os.environ, {"XDG_CACHE_HOME": str(self.base)}):
            cache = talos_vm.cache_directory()
            cache.mkdir(parents=True)
            for name in (*talos_vm.PINS, "other"):
                (cache / name).write_text("x")
            talos_vm.forget_downloads()
            self.assertEqual(["other"], [p.name for p in cache.iterdir()])
            (cache / "other").unlink()
            talos_vm.forget_downloads()
            self.assertFalse(cache.parent.exists())
            self.assertTrue(self.base.exists())

    def test_a_download_has_a_timeout_and_leaves_no_part(self):
        def silent(url, timeout):
            self.assertEqual(talos_vm.DOWNLOAD_TIMEOUT, timeout)
            raise TimeoutError("timed out")
        with mock.patch.dict(os.environ, {"XDG_CACHE_HOME": str(self.base)}), \
                mock.patch.object(talos_vm.urllib.request, "urlopen", silent):
            with self.assertRaisesRegex(SystemExit, "could not be fetched"):
                talos_vm.fetch("talosctl-linux-amd64")
            self.assertEqual([], list(talos_vm.cache_directory().iterdir()))

    def resolving(self, *addresses):
        return mock.patch.object(talos_vm.socket, "getaddrinfo", lambda *_: [(2, 1, 6, "", (a, 443)) for a in addresses])

    def test_the_proxy_goes_to_public_addresses_only(self):
        with self.resolving("142.250.185.82"):
            self.assertEqual("142.250.185.82", talos_vm.public_address("registry.k8s.io"))
        for addresses in (["127.0.0.1"], ["192.168.10.10"], ["10.5.0.2"], ["172.17.0.1"], ["169.254.169.254"], ["100.64.0.1"],
                          ["0.0.0.0"], ["224.0.0.251"], ["142.250.185.82", "192.168.10.10"], []):
            with self.subTest(addresses), self.resolving(*addresses), self.assertRaises(ValueError):
                talos_vm.public_address("registry.k8s.io")

    def ask(self, request):
        """What the proxy answers to [request], and where it connected."""
        ours, guest = socket.socketpair()
        far, server = socket.socketpair()
        connected = []

        def connect(address, timeout):
            connected.append(address)
            return far
        with mock.patch.object(talos_vm.socket, "create_connection", connect), ours, server:
            ours.sendall(request)
            thread = threading.Thread(target=talos_vm.proxy, args=(guest,))
            thread.start()
            answer = ours.recv(4096).split(b"\r\n")[0]
            received = b""
            if connected:
                server.settimeout(5)
                received = server.recv(4096)
                server.sendall(b"hello")
                self.assertEqual(b"hello", ours.recv(4096))
            ours.shutdown(socket.SHUT_WR)
            thread.join(5)
            self.assertFalse(thread.is_alive())
            guest.close()
        return answer, connected, received

    def test_the_proxy_takes_connect_to_port_443_alone_and_dials_what_it_checked(self):
        with self.resolving("142.250.185.82"):
            answer, connected, received = self.ask(b"CONNECT registry.k8s.io:443 HTTP/1.1\r\nHost: x\r\n\r\nfirst")
            self.assertEqual((b"HTTP/1.1 200 Connection established", [("142.250.185.82", 443)], b"first"), (answer, connected, received))
            for line in (b"CONNECT registry.k8s.io:50000", b"CONNECT registry.k8s.io:6443", b"GET http://registry.k8s.io/"):
                self.assertEqual((b"HTTP/1.1 403 Forbidden", [], b""), self.ask(line + b" HTTP/1.1\r\n\r\n"), line)
        with self.resolving("192.168.10.10"):
            self.assertEqual((b"HTTP/1.1 403 Forbidden", [], b""), self.ask(b"CONNECT talos.lan:443 HTTP/1.1\r\n\r\n"))


if __name__ == "__main__":
    unittest.main()
