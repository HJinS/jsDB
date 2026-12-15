"""Summarize ./gradlew stressTest results per repetition as Markdown.

Reads build/test-results/stress/iteration-<i>/TEST-*.xml and prints which tests failed in which repetition.
In CI the output is appended to $GITHUB_STEP_SUMMARY.
"""

import pathlib
import re
import sys
import xml.etree.ElementTree as ET

RESULTS_DIR = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "build/test-results/stress")
MESSAGE_LIMIT = 300


def iteration_number(path: pathlib.Path) -> int:
    match = re.fullmatch(r"iteration-(\d+)", path.name)
    return int(match.group(1)) if match else -1


def summarize_iteration(directory: pathlib.Path):
    ran, failures = 0, []
    for report in sorted(directory.glob("TEST-*.xml")):
        for case in ET.parse(report).getroot().iter("testcase"):
            if case.find("skipped") is not None:
                continue
            ran += 1
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is not None:
                message = (problem.get("message") or problem.get("type") or "").strip().splitlines()
                failures.append((case.get("classname"), case.get("name"), message[0][:MESSAGE_LIMIT] if message else ""))
    return ran, failures


def main() -> int:
    iterations = sorted((d for d in RESULTS_DIR.glob("iteration-*") if d.is_dir()), key=iteration_number)
    print("## Concurrency stress")
    if not iterations:
        print(f"No results under `{RESULTS_DIR}` - the build failed before any repetition ran.")
        return 0

    failed_iterations = 0
    rows = []
    for directory in iterations:
        ran, failures = summarize_iteration(directory)
        if failures:
            failed_iterations += 1
        for classname, name, message in failures:
            rows.append(f"| {iteration_number(directory)} | `{classname}` | {name} | {message.replace('|', '/')} |")
        if ran == 0:
            rows.append(f"| {iteration_number(directory)} | - | no test ran | - |")

    print(f"{len(iterations)} repetitions with results, {failed_iterations} with failures.")
    if rows:
        print()
        print("| repetition | spec | test | message |")
        print("|---|---|---|---|")
        print("\n".join(rows))
    return 0


if __name__ == "__main__":
    sys.exit(main())
