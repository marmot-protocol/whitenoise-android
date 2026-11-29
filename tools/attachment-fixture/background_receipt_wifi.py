"""One discovered open AP on this fixture's disposable emulator; no raw network diagnostics."""
from contextlib import ExitStack
import re
import shlex
import time

# Raw Android11/14/16 ScanResultUtil sources share this exact printf layout.
SCAN = re.compile(r"^  ([0-9a-fA-F:]{17})  (.{9})  (.{18})   (.{7})    (.{32})  (.*)$")
STATE_BUDGET_SECONDS = 30
OBSERVATION_INTERVAL_SECONDS = 0.05
SAVED = re.compile(r"^([0-9][0-9 ]{11}) (.*)$")
# Android11 shell labels and Android14/16 WifiConfiguration SECURITY_TYPE_NAMES.
SECURITY_NAME = (r"(?:open|wep|wpa2|wpa3|eap|unknown|null|wpa2-psk|wpa2-enterprise|wpa3-sae|"
                 r"wpa3 enterprise 192-bit|owe|wapi-psk|wapi-cert|wpa3 enterprise|"
                 r"passpoint r1/r2|passpoint r3|dpp)")
PRIMARY_SECURITY = re.compile(SECURITY_NAME + r"\^?(?:/" + SECURITY_NAME + r"\^?)*", re.IGNORECASE)


class WifiSetupError(ValueError):
    """Closed reason only; never network names, addresses or command output."""
    def __init__(self, reason, structure=None):
        super().__init__(reason)
        self.reason = reason
        self.structure = structure


def saved_row_structure(lines, index, *, frame_valid=False, id_checked=False, duplicate=False,
                        canonical_count=0, primary_count=0, security_seen=False,
                        same_ssid=False, same_security=False):
    """Bounded format facts only: no network values, addresses, names or name hashes."""
    row = lines[index]
    return {"line_count": min(len(lines), 66), "row_index": min(index, 65),
            "row_width": min(len(row), 65537),
            "has_control": any(ord(char) < 32 or ord(char) == 127 for char in row),
            "id_column_width": min(len(row), 12), "row_frame_valid": frame_valid,
            "id_checked": id_checked, "id_duplicate": duplicate,
            "id_negative_prefix": re.match(r"^-[0-9]+ +", row) is not None,
            "id_column_canonical": (re.fullmatch(r"[0-9]+ *", row[:12]) is not None
                                    and str(int(row[:12])).ljust(12) == row[:12]),
            "id_separator_at12": len(row) > 12 and row[12] == " ",
            "empty_security_tail": len(row) >= 46 and not row[46:].strip(),
            "duplicate_same_ssid": same_ssid, "duplicate_same_security": same_security,
            "canonical_candidate_count": min(canonical_count, 2),
            "primary_candidate_count": min(primary_count, 2), "primary_security_seen": security_seen}


def java_width(value):
    """Java printf pads by UTF-16 code units, not Python Unicode code points."""
    return len(value.encode("utf-16-le")) // 2


def open_access_point(output):
    lines = output.splitlines()
    if lines == ["No scan results"]:
        raise WifiSetupError("open_ap_missing")
    if len(output) > 65536 or len(lines) > 65:
        raise WifiSetupError("scan_output_unbounded")
    if not lines or " ".join(lines[0].split()) != "BSSID Frequency RSSI Age(sec) SSID Flags":
        raise WifiSetupError("scan_unreadable")
    candidates = []
    for line in lines[1:]:
        row = SCAN.fullmatch(line)
        if row is None or not re.fullmatch(r"(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}", row[1]):
            raise WifiSetupError("scan_row_unreadable")
        ssid = row[5].rstrip()
        if row[6] == "[ESS]":
            if not ssid or ssid != ssid.strip() or not ssid.isascii() or not ssid.isprintable():
                raise WifiSetupError("ap_name_unrepresentable")
            candidates.append(ssid)
    if not candidates:
        raise WifiSetupError("open_ap_missing")
    if len(candidates) != 1:
        raise WifiSetupError("open_ap_ambiguous")
    return candidates[0]


def saved_networks(output):
    lines = output.splitlines()
    if lines == ["No networks"]:
        return {}
    if len(output) > 65536 or len(lines) > 65:
        raise WifiSetupError("saved_network_output_unbounded")
    if not lines or " ".join(lines[0].split()) != "Network Id SSID Security type":
        raise WifiSetupError("saved_networks_unreadable")
    result = {}
    for index, line in enumerate(lines[1:], 1):
        row = SAVED.fullmatch(line)
        # The ID is a fixed minimum-width column; saved SSIDs may exceed 32 characters.
        if (row is None or len(row[1]) != 12
                or any(ord(char) < 32 or ord(char) == 127 for char in line)):
            raise WifiSetupError("saved_network_row_unreadable", saved_row_structure(
                lines, index, frame_valid=row is not None and len(row[1]) == 12))
        network_id = int(row[1].strip())
        candidates, canonical_candidates = set(), set()
        security_seen = False
        # At most 14 primary security names plus separators; never scan an unbounded suffix.
        suffix_start = max(0, len(row[2]) - 1024)
        for separator, char in enumerate(row[2][suffix_start:], suffix_start):
            if char != " ":
                continue
            ssid, security = row[2][:separator].rstrip(), row[2][separator + 1:].strip()
            if not security:
                continue
            canonical = (str(network_id).ljust(12) + " " + ssid
                         + " " * max(0, 32 - java_width(ssid)) + " " + security.ljust(4))
            primary_security = PRIMARY_SECURITY.fullmatch(security) is not None
            security_seen = security_seen or primary_security
            if canonical == line:
                if len(canonical_candidates) < 2:
                    canonical_candidates.add((ssid, security))
                if primary_security:
                    candidates.add((ssid, security))
        if len(candidates) != 1 or network_id in result:
            same_ssid = same_security = False
            if network_id in result and len(candidates) == 1:
                candidate_ssid, candidate_security = next(iter(candidates))
                if candidate_security.lower() in ("open", "open/owe^", "owe^"):
                    candidate_security = candidate_security.upper()
                same_ssid = candidate_ssid == result[network_id][0]
                same_security = candidate_security in result[network_id][1]
            if same_ssid and not same_security:
                # API31+ may expose one canonical row per security type for the same config ID.
                result[network_id] = (candidate_ssid, result[network_id][1] | {candidate_security})
                continue
            raise WifiSetupError("saved_network_row_unreadable", saved_row_structure(
                lines, index, frame_valid=True, id_checked=True, duplicate=network_id in result,
                canonical_count=len(canonical_candidates), primary_count=len(candidates), security_seen=security_seen,
                same_ssid=same_ssid, same_security=same_security))
        ssid, security = candidates.pop()
        if security.lower() in ("open", "open/owe^", "owe^"):
            security = security.upper()
        result[network_id] = (ssid, frozenset({security}))
    return result


def open_aliases(securities):
    """Every alias must be open-family, with an explicit OPEN representation retained."""
    return (bool(securities & {"OPEN", "OPEN/OWE^"})
            and securities <= {"OPEN", "OPEN/OWE^", "OWE^"})


class WifiAssociation:
    """Root runner owns cleanup even when the main Android process intentionally dies."""
    def __init__(self, shell, clock=time.monotonic, sleep=time.sleep):
        self.shell, self.clock, self.sleep = shell, clock, sleep
        self.stage = "initial_state"
        self.deadline = clock() + STATE_BUDGET_SECONDS
        status = self.command(self.deadline, "status").splitlines()
        if not status or status[0] not in ("Wifi is enabled", "Wifi is disabled"):
            raise WifiSetupError("initial_radio_unreadable")
        self.enabled = status[0] == "Wifi is enabled"
        self.connected = [line[len("Wifi is connected to "):].strip('"')
                          for line in status if line.startswith("Wifi is connected to ")]
        self.before = saved_networks(self.command(self.deadline, "list-networks"))
        self.ssid = None
        self.validation_settings = ExitStack()
        self.validation_configured = False

    def remaining(self, deadline):
        remaining = deadline - self.clock()
        if remaining <= 0:
            raise WifiSetupError(self.stage + "_deadline_expired")
        return remaining

    def command(self, deadline, *args):
        return self.shell("cmd", "wifi", *args, timeout=min(10, self.remaining(deadline)))

    def observe_radio(self, deadline, enabled):
        expected = "Wifi is enabled" if enabled else "Wifi is disabled"
        while True:
            status = self.command(deadline, "status").splitlines()
            if not status or status[0] not in ("Wifi is enabled", "Wifi is disabled"):
                raise WifiSetupError("radio_observation_unreadable")
            if status[0] == expected:
                return
            self.sleep(min(OBSERVATION_INTERVAL_SECONDS, self.remaining(deadline)))

    def validation_setting(self, setting, value):
        """Set one probe option and register its restoration before writing it."""
        tool, namespace, name = setting

        def read():
            """Read this probe option within the existing setup deadline."""
            return self.shell(tool, "get", namespace, name, timeout=min(10, self.remaining(self.deadline))).strip()

        prior = read()
        self.validation_settings.callback(self.restore_validation_setting, setting, prior)
        self.shell(tool, "put", namespace, name, value, timeout=min(10, self.remaining(self.deadline)))
        if read() != value:
            raise WifiSetupError("validation_setting_not_applied")

    def restore_validation_setting(self, setting, prior):
        """Restore a previously recorded value and verify the emulator accepted it."""
        tool, namespace, name = setting
        if prior == "null":
            self.shell(tool, "delete", namespace, name, timeout=10)
        else:
            self.shell(tool, "put", namespace, name, shlex.quote(prior), timeout=10)
        if self.shell(tool, "get", namespace, name, timeout=10).strip() != prior:
            raise WifiSetupError("validation_setting_not_restored")

    def prepare(self, validation_port=None):
        """Prepare an open AP and optionally use the fixture server for real validation probes."""
        if validation_port is not None:
            self.stage = "validation_setup"
            self.validation_configured = True
            self.validation_setting(("settings", "global", "captive_portal_http_url"),
                                    f"http://10.0.2.2:{validation_port}/__network-validation")
            self.validation_setting(("device_config", "connectivity", "captive_portal_use_https"), "0")
            self.validation_setting(("device_config", "connectivity", "dns_probe_private_ip_no_internet"), "0")
            # NetworkMonitor snapshots these options when a new Wi-Fi network connects.
            if self.enabled:
                self.command(self.deadline, "set-wifi-enabled", "disabled")
                self.observe_radio(self.deadline, False)
        self.stage = "radio_enable"
        self.command(self.deadline, "set-wifi-enabled", "enabled")
        self.observe_radio(self.deadline, True)
        self.stage = "scan"
        self.command(self.deadline, "start-scan")
        while True:
            try:
                ssid = open_access_point(self.command(self.deadline, "list-scan-results"))
                break
            except WifiSetupError as error:
                if error.reason != "open_ap_missing":
                    raise
                self.sleep(min(OBSERVATION_INTERVAL_SECONDS, self.remaining(self.deadline)))
        if any(value != ssid for value in self.connected):
            raise WifiSetupError("different_connection_present")
        if any(name == ssid and not open_aliases(securities) for name, securities in self.before.values()):
            raise WifiSetupError("saved_security_conflict")
        self.ssid = ssid
        return ssid.encode("ascii").hex()

    def cleanup(self):
        deadline = self.clock() + STATE_BUDGET_SECONDS
        self.stage = "config_cleanup"
        try:
            after = saved_networks(self.command(deadline, "list-networks"))
            owned = [(key, value) for key, value in after.items()
                     if key not in self.before and value[0] == self.ssid]
            if any(not open_aliases(value[1]) for _, value in owned):
                raise WifiSetupError("owned_security_conflict")
            for key, _ in owned:
                result = self.command(deadline, "forget-network", str(key))
                if "Forget successful" not in result:
                    raise WifiSetupError("owned_config_cleanup_unacknowledged")
            while True:
                remaining = saved_networks(self.command(deadline, "list-networks"))
                if any(key not in remaining or remaining[key] != value for key, value in self.before.items()):
                    raise WifiSetupError("prior_config_changed")
                if not any(key in remaining for key, _ in owned):
                    break
                self.sleep(min(OBSERVATION_INTERVAL_SECONDS, self.remaining(deadline)))
        finally:
            self.restore_radio()

    def restore_radio(self):
        """Restore settings and recreate the original Wi-Fi connection using its original probe."""
        self.stage = "radio_restore"
        try:
            with self.validation_settings:
                if self.validation_configured:
                    deadline = self.clock() + STATE_BUDGET_SECONDS
                    self.command(deadline, "set-wifi-enabled", "disabled")
                    self.observe_radio(deadline, False)
        finally:
            restore_deadline = self.clock() + STATE_BUDGET_SECONDS
            self.command(restore_deadline, "set-wifi-enabled", "enabled" if self.enabled else "disabled")
            self.observe_radio(restore_deadline, self.enabled)
