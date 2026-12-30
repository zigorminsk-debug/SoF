#!/usr/bin/env python3
"""Печатает упавшие JUnit-тесты как GitHub-аннотации (чтобы ошибки было видно без скачивания логов)."""
import glob
import re
import sys
import xml.etree.ElementTree as ET


def escape(value: str, limit: int = 1200) -> str:
    return value.replace("%", "%25").replace("\r", " ").replace("\n", " ")[:limit]


def main(pattern: str) -> int:
    annotated = 0
    for path in glob.glob(pattern, recursive=True):
        try:
            tree = ET.parse(path)
        except Exception:
            continue
        for case in tree.iter("testcase"):
            for failure in list(case.iter("failure")) + list(case.iter("error")):
                name = case.get("name", "?")
                message = (failure.get("message") or failure.text or "").strip()
                print(f"::error title=test {name}::{escape(message)}")
                annotated += 1
    if annotated == 0:
        for path in glob.glob(pattern, recursive=True):
            text = open(path, encoding="utf-8", errors="replace").read()
            for match in re.finditer(r"<testcase name=\"([^\"]+)\"", text):
                print(f"::error title=junit::{match.group(1)} (см. {path})")
                annotated += 1
    print(f"annotated {annotated} failing tests")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1] if len(sys.argv) > 1 else "**/test-results/**/*.xml"))
