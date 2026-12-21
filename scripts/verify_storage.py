"""Local DG-013 G03.4.3 regression. Use --fresh for isolated lifecycle tests."""
from pathlib import Path
import re
import secrets
import shutil
from collections import Counter
import json
import sys
import tempfile
from urllib.parse import urlencode

from provision_storage import (DOCKER, ROLES, Storage, http, main, one, readiness,
                               require, run, xml_root)

IAM = "{https://iam.amazonaws.com/doc/2010-05-08/}"
S3 = "{http://s3.amazonaws.com/doc/2006-03-01/}"


def validate(data, expected, action, payload=None, bucket=None, key=None):
    if expected in (403, 404):
        iam = action in ("CreateUser", "ListUsers")
        root = xml_root(data, IAM + "ErrorResponse" if iam else "Error")
        error = one(root, IAM + "Error") if iam else root
        code = one(error, (IAM if iam else "") + "Code")
        wanted = "AccessDenied" if expected == 403 else "NoSuchKey"
        require(len(root.findall(".//{*}Code")) == 1 and not len(code) and code.text == wanted,
                f"Expected one {wanted} error")
        return wanted
    if action in ("PUT", "DELETE"):
        require(data == b"", "Unexpected mutation response body")
    elif action == "GET":
        require(payload is not None and data == payload.encode(), "Payload mismatch")
    elif action == "ListUsers":
        root = xml_root(data, IAM + "ListUsersResponse")
        result = one(root, IAM + "ListUsersResult")
        names = {one(user, IAM + "UserName").text for user in
                 one(result, IAM + "Users").findall(IAM + "member")}
        require({"docgrid-" + r for r in ROLES} <= names, "Missing IAM users")
        require(one(result, IAM + "IsTruncated").text == "false", "Incomplete user listing")
    elif action == "ListBuckets":
        root = xml_root(data, S3 + "ListAllMyBucketsResult")
        names = {one(item, S3 + "Name").text for item in
                 one(root, S3 + "Buckets").findall(S3 + "Bucket")}
        require({"docgrid-originals", "docgrid-results"} <= names, "Missing buckets")
        return names
    elif action == "LIST":
        root = xml_root(data, S3 + "ListBucketResult")
        require(one(root, S3 + "Name").text == bucket and
                one(root, S3 + "Prefix").text == key.rsplit(".", 1)[0] and
                one(root, S3 + "IsTruncated").text == "false" and
                one(one(root, S3 + "Contents"), S3 + "Key").text == key,
                "Unexpected bucket listing")
    else:
        require(False, "Unknown operation")
    return ""


class Regression:
    def __init__(self, storage):
        self.storage = storage
        self.tag = secrets.token_hex(12)
        self.attempts = 0
        self.passed = Counter()
        self.cases = set()

    def request(self, role, method, path, expected, body="", payload=None, service="s3",
                group="data", key=None, timeout=10):
        pair = None if role == "anonymous" else self.storage.credential(role)
        action = method
        if service == "iam":
            action = body.split("&")[0].split("=")[1]
        elif path == "/":
            action = "ListBuckets"
        elif key:
            action = "LIST"
        bucket = path.split("?")[0].split("/")[1]
        case = (group, role, action, bucket)
        require(case not in self.cases, "Duplicate regression case")
        self.attempts += 1
        status, data = http(self.storage.url + path, pair, service, method, body, timeout)
        label = f"{role} {action} {bucket} HTTP={status}"
        require(status == expected, label + " unexpected response")
        value = validate(data, expected, action, payload, bucket, key)
        self.cases.add(case)
        self.passed[group] += 1
        print(f"PASS {label} {value if status >= 400 else ''}".rstrip())
        return value

    def iam(self, role, action, status, **params):
        self.request(role, "POST", "/", status,
                     urlencode(dict(Action=action, Version="2010-05-08", **params)),
                     service="iam", group="control" if role == "admin" else "management")

    def management(self):
        self.iam("admin", "ListUsers", 200)
        for role in ROLES:
            probe = f"dg-{role}-{self.tag}"
            self.request(role, "PUT", "/" + probe, 403, group="management")
            self.iam(role, "ListUsers", 403)
            self.iam(role, "CreateUser", 403, UserName=probe)
        users = self.storage.users()
        names = self.request("admin", "GET", "/", 200, group="control")
        for role in ROLES:
            probe = f"dg-{role}-{self.tag}"
            require(probe not in users and probe not in names, "Unexpected management side effect")
        print("NO_CREATION=PASS")

    def matrix(self, recreate):
        try:
            self.exercise(recreate)
            expected = Counter(data=24, anonymous=8, management=9, control=2,
                               cross_read=2, integrity=2, absence=2)
            if recreate:
                expected["recreation"] = 1
            require(self.passed == expected, "Incomplete regression coverage")
            for group, count in expected.items():
                print(f"{group.upper()}={self.passed[group]}/{count}")
        finally:
            print(f"HTTP_ATTEMPTS={self.attempts} HTTP_CHECKS={sum(self.passed.values())}")

    def exercise(self, recreate):
        original, result = "/docgrid-originals", "/docgrid-results"
        prefix = "iam-probes/" + self.tag
        probes = [(original, "api", "worker", ".txt"), (result, "worker", "api", ".json")]
        for bucket, writer, reader, suffix in probes:
            path = bucket + "/" + prefix + suffix
            self.request(writer, "PUT", path, 200, body=writer + self.tag)
            self.request(reader, "GET", path, 200, payload=writer + self.tag, group="cross_read")

        if recreate:
            def volume():
                return run("docker", "inspect", "--format",
                           '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Name}}{{end}}{{end}}',
                           self.storage.container)

            first, disk = self.storage.container, volume()
            self.storage.compose("up", "-d", "--force-recreate", "--no-deps", "seaweedfs")
            self.storage.provision(check=True)
            require(first != self.storage.container and disk and disk == volume(), "Recreation failed")
            readiness(lambda timeout: self.request(
                "worker", "GET", original + "/" + prefix + ".txt", 200,
                payload="api" + self.tag, group="recreation", timeout=timeout), "recreation")
            print("RECREATION_SAME_VOLUME=PASS")

        self.management()
        for bucket, writer, reader, suffix in probes:
            key = prefix + suffix
            path = bucket + "/" + key
            for role in (*ROLES, "anonymous"):
                group = "anonymous" if role == "anonymous" else "data"
                self.request(role, "GET", bucket + "?prefix=" + prefix,
                             200 if role == "recovery" else 403, group=group, key=key)
                if role != writer:
                    self.request(role, "PUT", path, 403, body="denied", group=group)
                if role != "recovery":
                    self.request(role, "DELETE", path, 403, group=group)
                allowed = role == "api" or (bucket == original and role == "worker")
                self.request(role, "GET", path, 200 if allowed else 403, group=group,
                             payload=writer + self.tag if allowed else None)
            self.request(reader, "GET", path, 200, payload=writer + self.tag, group="integrity")
            self.request("recovery", "DELETE", path, 204)
            self.request(reader, "GET", path, 404, group="absence")


OWNER = "org.docgrid.regression.owner"


def validate_lab(lab, volume):
    require(re.fullmatch(r"dg013-check-[0-9a-f]{16}", lab.project) and
            volume == lab.project + "_storage-data", "Unsafe test project")
    spec = json.loads(lab.compose("config", "--format", "json"))
    volumes = spec["volumes"]
    require(spec["name"] == lab.project and set(volumes) == {"storage-data"} and
            volumes["storage-data"]["name"] == volume and volumes["storage-data"]["external"]
            and set(spec["services"]) == {"seaweedfs", "storage-proxy"} and
            {n["name"] for n in spec["networks"].values()} ==
            {lab.project + "_storage", lab.project + "_ingress"},
            "Unexpected Compose ownership")


def check_volume(volume, owner):
    info, = json.loads(run("docker", "volume", "inspect", volume))
    require(info["Name"] == volume and (info["Labels"] or {}).get(OWNER) == owner,
            "Refusing foreign volume")


def prepare_lab(lab, volume, owner):
    validate_lab(lab, volume)
    require(not lab.compose("ps", "-aq") and
            volume not in run("docker", "volume", "ls", "-q").splitlines() and
            not run("docker", "volume", "ls", "-q", "--filter",
                    "label=com.docker.compose.project=" + lab.project) and
            not {lab.project + "_storage", lab.project + "_ingress"}.intersection(
                run("docker", "network", "ls", "--format", "{{.Name}}").splitlines()),
            "Test project collision")
    run("docker", "volume", "create", "--label", OWNER + "=" + owner, volume)
    check_volume(volume, owner)


def cleanup_lab(lab, volume, owner):
    validate_lab(lab, volume)
    check_volume(volume, owner)
    lab.compose("down")
    require(not lab.compose("ps", "-aq"), "Test containers remain")
    check_volume(volume, owner)
    run("docker", "volume", "rm", volume)
    require(volume not in run("docker", "volume", "ls", "-q").splitlines(), "Test volume remains")


def fresh():
    # Only this randomly named disposable project is eligible for recreation/cleanup.
    project = "dg013-check-" + secrets.token_hex(8)
    with tempfile.TemporaryDirectory(prefix=project) as folder:
        directory = Path(folder)
        shutil.copytree(DOCKER / "iam", directory / "iam")
        shutil.copyfile(DOCKER / "haproxy.storage.cfg", directory / "haproxy.storage.cfg")
        compose = (DOCKER / "compose.storage.yml").read_text()
        require(compose.count("127.0.0.1:8333:8333") == 1, "Unexpected port configuration")
        volume = project + "_storage-data"
        owner = secrets.token_hex(16)
        require(compose.rstrip().endswith("volumes:\n  storage-data:"), "Unexpected volume")
        compose = compose.replace("127.0.0.1:8333:8333", "127.0.0.1::8333")
        (directory / "compose.storage.yml").write_text(
            compose.rstrip() + f"\n    external: true\n    name: {volume}\n")
        lab = Storage(directory, project)
        prepare_lab(lab, volume, owner)
        try:
            lab.provision()
            before = [lab.credential(role) for role in (*ROLES, "admin")]
            lab.provision()
            require(before == [lab.credential(role) for role in (*ROLES, "admin")], "Key rotation")
            print("REPROVISION_UNCHANGED=PASS")
            Regression(lab).matrix(recreate=True)
        finally:
            cleanup_lab(lab, volume, owner)
        print("DISPOSABLE_STACK_REMOVED=PASS")


def verify():
    require(sys.argv[1:] in ([], ["--fresh"]), "Usage: verify_storage.py [--fresh]")
    if "--fresh" in sys.argv:
        fresh()
    else:
        storage = Storage()
        storage.provision(check=True)
        Regression(storage).matrix(recreate=False)
    print("RESULT=DG013_STORAGE_SECURITY_PASS")


if __name__ == "__main__":
    main(verify)
