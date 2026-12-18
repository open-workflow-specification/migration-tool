#!/usr/bin/env python3
"""
Refreshes the example fixtures used by the migration-tool test suite.

  * 0.8.x examples  -> extracted from the YAML blocks of the 0.8.x examples README
                       into src/test/resources/examples/v0.8/   (migration INPUTS)
  * main  examples  -> downloaded from the `main` branch examples directory
                       into src/test/resources/examples/v1.0/   (known-good 1.0 documents)

Usage: python3 scripts/fetch-examples.py
"""
import json
import re
import sys
import urllib.parse
import urllib.request
from pathlib import Path

REPO = "open-workflow-specification/specification"
README_08 = f"https://raw.githubusercontent.com/{REPO}/0.8.x/examples/README.md"
API_MAIN = f"https://api.github.com/repos/{REPO}/contents/examples?ref=main"
RAW_MAIN = f"https://raw.githubusercontent.com/{REPO}/main/examples/"

ROOT = Path(__file__).resolve().parent.parent / "src/test/resources/examples"


def get(url: str) -> str:
    if not url.startswith("https://"):
        raise ValueError(url)
    with urllib.request.urlopen(url, timeout=30) as r:  # noqa: S310 (https only)
        return r.read().decode("utf-8")


def slug(title: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", title.lower()).strip("-")


def yaml_parses(text: str) -> bool:
    try:
        import yaml  # PyYAML
    except ImportError:
        sys.exit("PyYAML is required: pip install pyyaml")
    try:
        yaml.safe_load(text)
        return True
    except yaml.YAMLError:
        return False


def fetch_08() -> int:
    out = ROOT / "v0.8"
    out.mkdir(parents=True, exist_ok=True)
    for old in list(out.glob("*.yaml")) + list(out.glob("*.json")):
        old.unlink()

    sections = re.split(r"^### ", get(README_08), flags=re.M)[1:]
    count = 0
    for section in sections:
        title, _, body = section.partition("\n")
        yaml_blocks = re.findall(r"```\s*yaml\n(.*?)```", body, flags=re.S)
        json_blocks = re.findall(r"```\s*json\n(.*?)```", body, flags=re.S)
        # a workflow block declares specVersion at the top level
        wf = [b for b in yaml_blocks if re.search(r"^specVersion:", b, flags=re.M)]
        wf_json = [b for b in json_blocks if '"specVersion"' in b]
        for i, block in enumerate(wf, 1):
            name = slug(title) + ("" if len(wf) == 1 else f"-{i}")
            if yaml_parses(block):
                (out / f"{name}.yaml").write_text(block, encoding="utf-8")
            elif len(wf_json) == len(wf):
                # The README's YAML block has an upstream indentation typo; the JSON
                # block of the same example is well-formed, so use that instead.
                print(f"  note: {name}: README YAML is malformed, using its JSON block")
                (out / f"{name}.json").write_text(wf_json[i - 1], encoding="utf-8")
            else:
                sys.exit(f"{name}: malformed YAML and no matching JSON block")
            count += 1
    return count


def fetch_main() -> int:
    out = ROOT / "v1.0"
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("*.yaml"):
        old.unlink()

    count = 0
    for entry in json.loads(get(API_MAIN)):
        if not entry["name"].endswith((".yaml", ".yml")):
            continue
        name = entry["name"].replace(" ", "-")
        (out / name).write_text(
            get(RAW_MAIN + urllib.parse.quote(entry["name"])), encoding="utf-8")
        count += 1
    return count


if __name__ == "__main__":
    print(f"v0.8 fixtures: {fetch_08()}")
    print(f"v1.0 fixtures: {fetch_main()}")
    sys.exit(0)
