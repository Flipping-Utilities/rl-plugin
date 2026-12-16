#!/usr/bin/env python3
"""Render packager output as text, never as trusted Markdown or workflow commands."""

import html
import os
from pathlib import Path
import re
import sys


output = Path(sys.argv[1])
status = int(sys.argv[2])
parts = ["## RuneLite Plugin Hub check\n", f"**{'Passed' if status == 0 else 'Failed'}** (exit {status}).\n"]
environment = output / "environment.txt"
if environment.exists():
    parts.append(f"<pre>{html.escape(environment.read_text())}</pre>\n")
jar = output / "flipping-utilities.jar"
if jar.exists():
    parts.append(f"Package size: {jar.stat().st_size:,} bytes.\n")
parts.append(
    "This runs RuneLite's build, metadata, dependency, API and package checks. "
    "It does not perform Plugin Hub's separate automated or human review.\n"
)
reason_file = output / "failure-reason.txt"
reason_file.unlink(missing_ok=True)
log = output / "packager.log"
if log.exists():
    text = log.read_text(errors="replace")
    text = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", text)
    if status != 0:
        # The packager reports rejections (deprecated APIs, disallowed dependencies, size...) as a
        # PluginBuildException in the middle of the log; lift its message out of the stack trace.
        lines = text.splitlines()
        reason = []
        for i, line in enumerate(lines):
            match = re.search(r"PluginBuildException: (.*)", line)
            if match:
                reason = [match.group(1)]
                for follow in lines[i + 1:]:
                    if not follow.strip() or re.match(r"\s+at ", follow) or follow.startswith("Caused by"):
                        break
                    reason.append(follow)
                break
        if reason:
            reason_text = "\n".join(reason)[:4000]
            reason_file.write_text(reason_text)
            parts.append(f"### Failure reason\n\n<pre>{html.escape(reason_text)}</pre>\n")
    excerpt = "\n".join(text.splitlines()[-100:])[-16000:]
    parts.append(f"<details open><summary>Last 100 log lines</summary><pre>{html.escape(excerpt)}</pre></details>\n")
parts.append("The `plugin-hub-check` artifact includes the full log and any generated package.\n")
report = "\n".join(parts)
(output / "summary.md").write_text(report)
if os.environ.get("GITHUB_STEP_SUMMARY"):
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
        summary.write(report)
