#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

fail() {
  echo "::error::$*" >&2
  exit 1
}

for required in \
  gradle/verification-metadata.xml \
  app/gradle.lockfile \
  gradle/wrapper/gradle-wrapper.properties \
  gradle/wrapper/gradle-wrapper.jar; do
  [[ -s "$required" ]] || fail "Required build-security input is missing or empty: $required"
done

python3 - <<'PY'
import re
import sys
import tomllib
import xml.etree.ElementTree as ET
from pathlib import Path

def fail(message: str) -> None:
    print(f"::error::{message}", file=sys.stderr)
    raise SystemExit(1)

metadata_path = Path("gradle/verification-metadata.xml")
try:
    root = ET.parse(metadata_path).getroot()
except (ET.ParseError, OSError) as exc:
    fail(f"Cannot parse Gradle verification metadata: {exc}")

def local_name(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]

configuration = next(
    (node for node in root if local_name(node.tag) == "configuration"),
    None,
)
if configuration is None:
    fail("Gradle verification metadata has no configuration section.")

verify_metadata = next(
    (node for node in configuration if local_name(node.tag) == "verify-metadata"),
    None,
)
if verify_metadata is None or (verify_metadata.text or "").strip().lower() != "true":
    fail("Gradle metadata verification must be enabled (verify-metadata=true).")

sha256_count = 0
for node in root.iter():
    if local_name(node.tag) == "sha256":
        value = node.attrib.get("value", "")
        if not re.fullmatch(r"[0-9a-fA-F]{64}", value):
            fail(f"Invalid SHA-256 value in {metadata_path}: {value!r}")
        sha256_count += 1
if sha256_count == 0:
    fail("No SHA-256 checksums were found in Gradle verification metadata.")

catalog = tomllib.loads(Path("gradle/libs.versions.toml").read_text(encoding="utf-8"))
for key, value in catalog.get("versions", {}).items():
    version = str(value)
    if (
        "+" in version
        or "SNAPSHOT" in version.upper()
        or version.lower().startswith("latest.")
        or version.startswith(("[", "("))
    ):
        fail(f"Dynamic dependency/plugin version is not allowed: {key}={version}")

# The root build has no project dependency configurations; Gradle correctly
# emits only the app lockfile. Plugin artifacts are covered by verification metadata.
for lock_path in (Path("app/gradle.lockfile"),):
    content = lock_path.read_text(encoding="utf-8")
    if not content.strip():
        fail(f"Gradle lockfile is empty: {lock_path}")
    if re.search(r"(^|[=:])[^\n]*(-SNAPSHOT|latest\.|\+)", content, re.IGNORECASE):
        fail(f"Dynamic/changing dependency entry found in {lock_path}")

print(
    f"Gradle dependency controls valid: {sha256_count} SHA-256 entries; "
    "app lockfile present; catalog versions are fixed."
)
PY

python3 - <<'PY'
import re
import sys
from pathlib import Path

bad = []
checked = 0
for workflow in sorted(Path(".github/workflows").glob("*.yml")):
    for number, line in enumerate(workflow.read_text(encoding="utf-8").splitlines(), 1):
        match = re.match(r"^\s*uses:\s*([^\s#]+)", line)
        if not match:
            continue
        reference = match.group(1)
        if reference.startswith("./") or reference.startswith("docker://"):
            continue
        checked += 1
        if not re.fullmatch(r"(?:[A-Za-z0-9_.-]+/)+[A-Za-z0-9_.-]+@[0-9a-f]{40}", reference):
            bad.append(f"{workflow}:{number}: {reference}")
if bad:
    print("::error::Unpinned or non-immutable GitHub Action references:", file=sys.stderr)
    print("\n".join(bad), file=sys.stderr)
    raise SystemExit(1)
if checked == 0:
    print("::error::No externally referenced GitHub Actions were audited.", file=sys.stderr)
    raise SystemExit(1)
print(f"GitHub Actions pin audit passed: {checked} action references use full commit SHAs.")
PY

echo "621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8  gradle/wrapper/gradle-wrapper.jar" \
  | sha256sum --check --strict
grep -Eq '^distributionSha256Sum=[0-9a-f]{64}$' gradle/wrapper/gradle-wrapper.properties \
  || fail "Gradle distribution ZIP is not SHA-256 pinned."

echo "Build/release supply-chain checks passed."
