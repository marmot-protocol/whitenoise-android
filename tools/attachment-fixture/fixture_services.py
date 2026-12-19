"""Shared lifetime of the local attachment server, relay and same-port ADB reverse bindings."""

import subprocess
import threading


class FixtureServices:
    """Record successful steps so a runner can unwind partial setup after collecting its report."""

    def __init__(self, server, relay, adb_command, adb, serial):
        """Take ownership of both listening sockets before either service is started."""
        self.server = server
        self.relay = relay
        self.command = adb_command
        self.adb = adb
        self.serial = serial
        self.threads = []
        self.forwards = []

    def start(self):
        """Start both listeners and return their ports before any optional Wi-Fi setup."""
        for service in (self.server, self.relay):
            thread = threading.Thread(target=service.serve_forever, daemon=True)
            thread.start()
            self.threads.append(thread)
        return self.server.server_port, self.relay.port

    def bind(self, ports):
        """Claim only free reverse bindings and keep track of those we actually acquired."""
        for port in ports:
            self.command(self.adb, self.serial, "reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}")
            self.forwards.append(port)

    def close(self):
        """Release acquired bindings and both sockets. Report any failure to remove a binding."""
        cleanup_failed = False
        for port in self.forwards:
            try:
                self.command(self.adb, self.serial, "reverse", "--remove", f"tcp:{port}")
            except (subprocess.SubprocessError, OSError):
                cleanup_failed = True
        for index, service in enumerate((self.server, self.relay)):
            # shutdown waits for serve_forever, so a listener whose thread failed to start must skip it.
            if index < len(self.threads):
                service.shutdown()
            service.server_close()
        for thread in self.threads:
            thread.join(5)
        return cleanup_failed
