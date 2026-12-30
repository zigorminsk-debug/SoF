#!/usr/bin/env python3
"""Stamps version.json and appends a row to docs/BUILDS.md. Called by CI after a successful release."""
import json, os, subprocess, sys

def main() -> int:
    if len(sys.argv) < 3:
        print("usage: bump_build.py <build_number> <version>")
        return 2
    number, version = sys.argv[1], sys.argv[2]

    with open("version.json") as f:
        data = json.load(f)
    data["buildNumber"] = int(number)
    data["version"] = version
    data["builtAt"] = subprocess.check_output(
        ["date", "-u", "+%Y-%m-%dT%H:%M:%SZ"], text=True).strip()
    data["lastCommit"] = os.environ.get("GITHUB_SHA", "")[:12]
    with open("version.json", "w") as f:
        json.dump(data, f, indent=2)
        f.write("\n")

    line = "| {n} | {v} | {d} | [build-{n}](https://github.com/{repo}/releases/tag/build-{n}) |\n".format(
        n=number, v=version, d=data["builtAt"][:10],
        repo=os.environ.get("GITHUB_REPOSITORY", "zigorminsk-debug/SoF"))
    with open("docs/BUILDS.md") as f:
        text = f.read()
    if "| {} |".format(number) not in text:
        if not text.endswith("\n"):
            text += "\n"
        text += line
        with open("docs/BUILDS.md", "w") as f:
            f.write(text)
    print("stamped", number, version)
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
