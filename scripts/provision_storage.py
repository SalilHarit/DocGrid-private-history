"""DG-013 local SeaweedFS bootstrap. No secret arguments or raw provider output."""
import csv
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time
from xml.etree import ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
DOCKER = ROOT / "infrastructure/docker"
ROLES = ("api", "worker", "recovery")
ADMIN = "docgrid-bootstrap-admin"


class Failure(Exception):
    pass


def require(ok, message):
    if not ok:
        raise Failure(message)


def run(*args, data=None, timeout=45):
    # Never include argv, stdin, provider output or exception details in evidence.
    result = subprocess.run(args, input=data, cwd=ROOT, capture_output=True, timeout=timeout)
    require(result.returncode == 0, f"{args[0]} operation failed")
    return result.stdout.decode().strip()


class TransportFailure(Failure):
    """No HTTP response was received. Only safe readiness reads may retry."""


def readiness(operation, label):
    deadline = time.monotonic() + 30
    for attempt in range(1, 11):
        remaining = deadline - time.monotonic()
        require(remaining > 0, f"{label} readiness deadline exceeded")
        try:
            return operation(min(10, remaining))
        except TransportFailure:
            print(f"TRANSPORT_RETRYABLE={label} ATTEMPT={attempt}")
            if attempt == 10:
                raise
            time.sleep(min(1, max(0, deadline - time.monotonic())))


def http(url, pair, service, method, body, timeout):
    config = []
    if pair:
        key, secret = pair
        config += [f'aws-sigv4 = "aws:amz:us-east-1:{service}"', f'user = "{key}:{secret}"']
    if method in ("PUT", "POST"):
        config.append(f'data-binary = "{body}"')
    result = subprocess.run(
        ["curl", "-q", "--silent", "--noproxy", "*", "--connect-timeout", "3",
         "--max-time", str(max(0.001, timeout)), "--max-filesize", "1048576",
         "--config", "-", "--request", method, "--write-out", "%{http_code}", url],
        input=("\n".join(config) + "\n").encode(), capture_output=True, timeout=timeout + 1)
    if result.returncode in (7, 28, 52, 56) and result.stdout in (b"", b"000"):
        raise TransportFailure(f"curl exit {result.returncode} without HTTP response")
    require(result.returncode == 0, f"curl exit {result.returncode}")
    require(re.fullmatch(rb"[1-5]\d\d", result.stdout[-3:]), "Missing HTTP status")
    return int(result.stdout[-3:]), result.stdout[:-3]


def xml_root(data, tag):
    require(b"<!DOCTYPE" not in data.upper(), "Unexpected XML doctype")
    root = ET.fromstring(data)
    require(root.tag == tag, "Unexpected XML root")
    return root


def one(parent, tag):
    children = parent.findall(tag)
    require(len(children) == 1, "Missing or duplicate XML field")
    return children[0]


def publish(path, record):
    # Same-directory hard link publishes a fully written inode. No replace fallback.
    pending = tempfile.NamedTemporaryFile(mode="w", dir=path.parent, prefix=".pending-",
                                           delete=False, encoding="utf-8")
    temp = Path(pending.name)
    try:
        with pending:
            json.dump(record, pending)
            pending.flush()
            os.fsync(pending.fileno())
        os.link(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def normalized(document):
    # SeaweedFS collapses singleton arrays. Keep all other fields for drift checks.
    for item in document["Statement"]:
        for field in ("Action", "Resource"):
            value = item[field]
            item[field] = sorted(value if isinstance(value, list) else [value])
    return document


class Storage:
    def __init__(self, directory=DOCKER, project="docgrid-storage"):
        self.directory = directory
        self.project = project
        self.keys = directory / "secrets"
        require(not self.keys.is_symlink() and not self.keys.is_junction(), "Unsafe secrets path")
        if directory == DOCKER:
            for filename in ["s3.json", *[f"docgrid-{role}.json" for role in ROLES]]:
                path = (self.keys / filename).relative_to(ROOT).as_posix()
                run("git", "check-ignore", "--quiet", "--", path)
                require(not run("git", "ls-files", "--", path), "Tracked secret path")

    def compose(self, *args):
        return run("docker", "compose", "-p", self.project, "-f",
                   str(self.directory / "compose.storage.yml"), *args, timeout=90)

    def shell(self, command):
        output = run("docker", "exec", "-i", self.container, "weed", "shell",
                     data=(command + "\nexit\n").encode(), timeout=10)
        require(not re.search(r"(?i)error|failed|already exists|unknown command|not found", output),
                "IAM operation rejected")
        return output

    def users(self):
        return {u["name"]: u for u in json.loads(self.shell("s3.user.list"))}

    def connect(self):
        self.container = self.compose("ps", "-q", "seaweedfs")
        require(re.fullmatch("[a-f0-9]{12,64}", self.container), "Expected one running storage server")
        mapping = self.compose("port", "storage-proxy", "8333")
        require(re.fullmatch(r"127\.0\.0\.1:\d+", mapping), "Expected loopback proxy")
        info = json.loads(run("docker", "inspect", self.container))[0]
        network = self.project + "_storage"
        require(set(info["NetworkSettings"]["Networks"]) == {network}
                and not info["HostConfig"]["PortBindings"]
                and run("docker", "network", "inspect", network, "--format",
                        "{{.Internal}} {{len .Containers}}") == "true 2",
                "Storage network must be private to provider and proxy")
        require(any(m["Destination"] == "/etc/seaweedfs/s3.json" and not m["RW"]
                    for m in info["Mounts"]), "Missing read-only bootstrap mount")
        proxy = self.compose("ps", "-q", "storage-proxy")
        ports = json.loads(run("docker", "inspect", proxy))[0]["NetworkSettings"]["Ports"]
        require({k:v for k,v in ports.items() if v} == {
            "8333/tcp": [{"HostIp": "127.0.0.1", "HostPort": mapping.split(":")[1]}]},
            "Unexpected proxy bindings")
        self.url = "http://" + mapping
        print("PRIVATE_NETWORK_AND_PROXY=PASS")
        # Authentication is checked separately from command readiness.
        return self.users()

    def credential(self, role, create=False):
        admin = role == "admin"
        name = ADMIN if admin else "docgrid-" + role
        path = self.keys / ("s3.json" if admin else name + ".json")
        require(not path.is_symlink(), "Unsafe credential file")
        if create and not path.exists():
            pair = dict(accessKey="dg" + secrets.token_hex(12), secretKey=secrets.token_hex(32))
            record = {"name": name, **pair}
            if admin:
                record = {"identities": [dict(name=name, credentials=[pair],
                                             actions=["Admin", "Read", "List", "Tagging", "Write"])]}
            publish(path, record)
        require(path.is_file(), f"Missing credential for {role}")
        try:
            record = json.loads(path.read_text(encoding="utf-8-sig"))
        except (ValueError, OSError):
            raise Failure(f"Cannot read {role} credential. Restore the original file") from None
        if admin:
            record, = record["identities"]
        require(record["name"] == name, "Credential identity mismatch")
        if admin:
            record, = record["credentials"]
        pair = record["accessKey"], record["secretKey"]
        require(all(re.fullmatch(r"[A-Za-z0-9_-]{16,128}", v) for v in pair), "Bad key format")
        return pair

    def policies(self, create):
        inventory = self.shell("s3.policy -list")
        for role in ROLES:
            name = "docgrid-" + role
            policy = self.directory / "iam" / (name + ".json")
            expected = normalized(json.loads(policy.read_text(encoding="utf-8-sig")))
            if f"Name: {name}" not in inventory.splitlines():
                require(create, f"Missing policy {name}")
                # Only public policy JSON is copied to the provider.
                remote = f"/tmp/{name}-{secrets.token_hex(8)}.json"
                run("docker", "cp", str(policy), self.container + ":" + remote)
                try:
                    self.shell(f"s3.policy -put -name {name} -file {remote}")
                finally:
                    run("docker", "exec", self.container, "rm", "-f", remote)
            actual = normalized(json.loads(self.shell(f"s3.policy -get -name {name}")))
            require(actual == expected, f"Policy drift for {name}")

    def prove(self, name, pair):
        # Bind the exact active key to the local pair, including proof of the secret.
        user = json.loads(self.shell(f"s3.user.show -name {name}"))
        keys = user["credentials"]
        require(user["name"] == name and user["status"] == "enabled" and len(keys) == 1
                and keys[0]["status"] == "Active" and keys[0]["access_key"] == pair[0],
                f"Unverified key for {name}")
        ns = "{https://sts.amazonaws.com/doc/2011-06-15/}"
        body = "Action=GetCallerIdentity&Version=2011-06-15"
        def identify(timeout):
            self.identity_attempts += 1
            return http(self.url + "/", pair, "sts", "POST", body, timeout)
        status, data = readiness(identify, name)
        require(status == 200, f"Identity proof failed for {name} HTTP={status}")
        result = one(xml_root(data, ns + "GetCallerIdentityResponse"), ns + "GetCallerIdentityResult")
        require(one(result, ns + "UserId").text == name and
                one(result, ns + "Arn").text.endswith("/" + name), f"Caller mismatch for {name}")
        self.identity_checks += 1

    def provision(self, check=False):
        if not check and not self.keys.exists():
            self.keys.mkdir(mode=0o700)
            if os.name == "nt":
                sid = next(csv.reader([run("whoami", "/user", "/fo", "csv", "/nh")]))[1]
                run("icacls", str(self.keys), "/inheritance:r", "/grant:r",
                    f"*{sid}:(OI)(CI)F", "*S-1-5-18:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F")
        admin_path = self.keys / "s3.json"
        if not admin_path.exists():
            volumes = run("docker", "volume", "ls", "-q", "--filter",
                          "label=com.docker.compose.project=" + self.project)
            require(not volumes and not any(self.keys.glob("docgrid-*.json")),
                    "Restore original bootstrap file before proceeding")
        admin = self.credential("admin", create=not check)
        if not check:
            self.compose("up", "-d", "--no-recreate", "--wait")
        users = self.connect()
        require(ADMIN in users, "Unexpected bootstrap identity")
        pairs = {"docgrid-" + role: self.credential(role, create=not check and
                                                   "docgrid-" + role not in users)
                 for role in ROLES}
        require(all(len(set(field)) == len(pairs) + 1 for field in zip(admin, *pairs.values())),
                "Duplicate credentials")
        self.identity_attempts = self.identity_checks = 0
        self.prove(ADMIN, admin)
        # No policy grants until every principal has proved ownership.
        for name, pair in pairs.items():
            if name not in users:
                require(not check, f"Missing identity {name}")
                self.shell(f"s3.user.create -name {name} -access_key {pair[0]} -secret_key {pair[1]}")
            self.prove(name, pair)
            user = self.users()[name]
            require(user["status"] == "enabled" and user["keys"] == 1 and
                    user["policies"] in ([], [name]), f"Unexpected identity state for {name}")
        self.policies(not check)
        for name, pair in pairs.items():
            if not self.users()[name]["policies"] and not check:
                self.prove(name, pair)
                self.shell(f"s3.policy.attach -policy {name} -user {name}")
            require(self.users()[name]["policies"] == [name], f"Unexpected policies for {name}")
            print(f"IDENTITY_POLICY_PASS={name}")
        print(f"STS_ATTEMPTS={self.identity_attempts} STS_CHECKS={self.identity_checks}")


def main(operation):
    try:
        operation()
    except Failure as error:
        sys.exit(f"FAIL: {error}")
    except Exception as error:
        sys.exit(f"FAIL: {type(error).__name__} (details suppressed to protect credentials)")


if __name__ == "__main__":
    def provision():
        require(sys.argv[1:] in ([], ["--check"]), "Usage: provision_storage.py [--check]")
        Storage().provision(check="--check" in sys.argv)
        print("RESULT=DG013_STORAGE_INVENTORY_VERIFIED")

    main(provision)
