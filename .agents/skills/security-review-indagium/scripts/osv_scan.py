#!/usr/bin/env python3
"""Lists the known vulnerabilities of every Maven dependency in a Gradle lockfile, from OSV.dev.

Usage: python3 -I osv_scan.py [path/to/gradle.lockfile]

Sends only public coordinates (group:artifact and version) to api.osv.dev; nothing about the project.
Prints one Markdown table row per (dependency, advisory): whether the dependency ships in the app
(desktopRuntimeClasspath) or only builds or tests it, the advisory ids and CVE aliases, severity,
the versions that fix it, and the summary.
"""
import json
import subprocess
import sys

OSV = "https://api.osv.dev/v1"
BATCH = 500
SHIPPED = "desktopRuntimeClasspath"


# curl, not urllib: a python.org Python on macOS has no CA certificates until its installer step runs.
def curl(path, body=None):
    command = ["curl", "-sS", "--fail", "-m", "60", f"{OSV}{path}"]
    if body is not None:
        command += ["-H", "Content-Type: application/json", "--data-binary", "@-"]
    result = subprocess.run(command, input=json.dumps(body) if body is not None else None, capture_output=True, text=True, check=True)
    return json.loads(result.stdout)


def post(path, body):
    return curl(path, body)


def get(path):
    return curl(path)


def read_lockfile(path):
    deps = []
    with open(path, encoding="utf-8") as lockfile:
        for line in lockfile:
            line = line.strip()
            if not line or line.startswith("#") or line.startswith("empty="):
                continue
            coordinates, _, configurations = line.partition("=")
            group, artifact, version = coordinates.split(":")[:3]
            deps.append((f"{group}:{artifact}", version, SHIPPED in configurations.split(",")))
    return deps


def severity(vuln):
    level = (vuln.get("database_specific") or {}).get("severity")
    if level:
        return level
    scores = [s.get("score", "") for s in vuln.get("severity", [])]
    return scores[0] if scores else "?"


def fixed_versions(vuln, name):
    fixes = []
    for affected in vuln.get("affected", []):
        if affected.get("package", {}).get("name") != name:
            continue
        for version_range in affected.get("ranges", []):
            fixes += [event["fixed"] for event in version_range.get("events", []) if "fixed" in event]
    return ", ".join(sorted(set(fixes))) or "none listed"


def main():
    deps = read_lockfile(sys.argv[1] if len(sys.argv) > 1 else "gradle.lockfile")
    hits = []
    for start in range(0, len(deps), BATCH):
        chunk = deps[start:start + BATCH]
        queries = [{"package": {"ecosystem": "Maven", "name": name}, "version": version} for name, version, _ in chunk]
        for dep, result in zip(chunk, post("/querybatch", {"queries": queries})["results"]):
            hits += [(dep, vuln["id"]) for vuln in result.get("vulns", [])]
    print(f"Scanned {len(deps)} locked dependencies ({sum(1 for d in deps if d[2])} ship in the app); {len(hits)} advisories.\n")
    if not hits:
        return
    print("| Dependency | Version | Ships | Advisory | Aliases | Severity | Fixed in | Published | Summary |")
    print("|---|---|---|---|---|---|---|---|---|")
    details = {}
    for (name, version, ships), vuln_id in sorted(hits, key=lambda hit: (not hit[0][2], hit[0][0])):
        vuln = details.setdefault(vuln_id, get(f"/vulns/{vuln_id}"))
        aliases = ", ".join(a for a in vuln.get("aliases", []) if a.startswith("CVE-")) or "-"
        summary = (vuln.get("summary") or vuln.get("details", "")).replace("\n", " ").replace("|", "/")[:140]
        print(
            f"| {name} | {version} | {'yes' if ships else 'build/test only'} | {vuln_id} | {aliases} | {severity(vuln)} | "
            f"{fixed_versions(vuln, name)} | {vuln.get('published', '')[:10]} | {summary} |"
        )


if __name__ == "__main__":
    main()
