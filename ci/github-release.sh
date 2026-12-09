#!/usr/bin/env bash
#
# Creates (or updates) the GitHub Release for an existing tag and uploads the build artifacts.
#
#   GH_TOKEN=... ci/github-release.sh <version>      # e.g. 1.0.0 (tag v1.0.0 must exist)
#
# Release notes: every commit since the previous v* tag, with its full message, except the
# release bookkeeping commits ([release] ..., ci: bump version ..., [maven-release-plugin] ...),
# followed by the artifact list and deployment instructions.
# Requires: git, curl, python3, sha256sum. Idempotent: re-running replaces the assets.

set -euo pipefail

VERSION=${1:?usage: github-release.sh <version>}
REPO=${GITHUB_REPOSITORY:-adobexp/aemaacs-logforwarding-loki-adaptor}
TAG="v$VERSION"
API=https://api.github.com
UPLOADS=https://uploads.github.com
: "${GH_TOKEN:?GH_TOKEN must be set}"

DIST="target/aemaacs-logforwarding-loki-adaptor-$VERSION-dist.tar.gz"
JAR="target/aemaacs-logforwarding-loki-adaptor-$VERSION.jar"
SUMS="target/SHA256SUMS"
for f in "$DIST" "$JAR"; do [ -f "$f" ] || { echo "missing $f" >&2; exit 1; }; done
(cd target && sha256sum "$(basename "$DIST")" "$(basename "$JAR")" > SHA256SUMS)

git rev-parse -q --verify "refs/tags/$TAG" >/dev/null || { echo "tag $TAG not found" >&2; exit 1; }
PREV=$(git describe --tags --abbrev=0 --match 'v*' "$TAG^" 2>/dev/null || true)
RANGE=${PREV:+$PREV..}$TAG

NOTES=$(mktemp)
python3 - "$RANGE" "$VERSION" "$PREV" "$REPO" > "$NOTES" <<'PY'
import subprocess, sys
rng, version, prev, repo = sys.argv[1:5]
raw = subprocess.check_output(["git", "log", "--no-merges", "--format=%H%x1f%s%x1f%b%x1e", rng], text=True)
out = []
for rec in raw.split("\x1e"):
    rec = rec.strip("\n")
    if not rec:
        continue
    sha, subject, body = (rec.split("\x1f") + ["", ""])[:3]
    if subject.startswith(("[maven-release-plugin]", "[release]", "ci: bump version")):
        continue
    body = "\n".join(l for l in body.strip().splitlines() if not l.lower().startswith("co-authored-by:")).strip()
    out.append(f"### {subject}\n" + (f"\n{body}\n" if body else "") + f"\n_Commit {sha[:7]}_\n")
print(f"## What's changed{' since ' + prev if prev else ''}\n")
print("\n".join(out) if out else "_No changes other than release preparation._\n")
print(f"""## Artifacts

| File | Purpose |
|---|---|
| `aemaacs-logforwarding-loki-adaptor-{version}-dist.tar.gz` | Deployable bundle: jar, `install.sh`, default config, systemd unit, Apache vhost template |
| `aemaacs-logforwarding-loki-adaptor-{version}.jar` | Runnable jar (`java -jar`, Java 11+) |
| `SHA256SUMS` | Checksums of the two files above |

## Deploy

On the target host (see the README for first-install options such as the token and the Apache vhost):

```bash
curl -fLO https://github.com/{repo}/releases/download/v{version}/aemaacs-logforwarding-loki-adaptor-{version}-dist.tar.gz
tar xzf aemaacs-logforwarding-loki-adaptor-{version}-dist.tar.gz
sudo aemaacs-loki-adaptor-{version}/install.sh
```
""")
PY

auth=(-H "Authorization: Bearer $GH_TOKEN" -H "Accept: application/vnd.github+json" -H "X-GitHub-Api-Version: 2022-11-28")
json_get() { python3 -c "import json,sys; print(json.load(sys.stdin).get('$1') or '')"; }

PAYLOAD=$(python3 - "$TAG" "$NOTES" <<'PY'
import json, sys
tag, notes = sys.argv[1], open(sys.argv[2]).read()
print(json.dumps({"tag_name": tag, "name": tag, "body": notes, "draft": False, "prerelease": False}))
PY
)

RESP=$(mktemp)
code=$(curl -sS -o "$RESP" -w '%{http_code}' "${auth[@]}" -X POST "$API/repos/$REPO/releases" -d "$PAYLOAD")
if [ "$code" = "201" ]; then
    echo "Created release $TAG"
elif [ "$code" = "422" ]; then
    code=$(curl -sS -o "$RESP" -w '%{http_code}' "${auth[@]}" "$API/repos/$REPO/releases/tags/$TAG")
    [ "$code" = "200" ] || { echo "Could not read existing release $TAG (HTTP $code)" >&2; cat "$RESP" >&2; exit 1; }
    id=$(json_get id < "$RESP")
    curl -sS -o /dev/null "${auth[@]}" -X PATCH "$API/repos/$REPO/releases/$id" -d "$PAYLOAD"
    echo "Updated existing release $TAG"
else
    echo "Creating release failed (HTTP $code)" >&2; cat "$RESP" >&2; exit 1
fi
RELEASE_ID=$(json_get id < "$RESP")
HTML_URL=$(json_get html_url < "$RESP")

# Replace assets with the same name, then upload.
existing=$(curl -sS "${auth[@]}" "$API/repos/$REPO/releases/$RELEASE_ID/assets?per_page=100")
for f in "$DIST" "$JAR" "$SUMS"; do
    name=$(basename "$f")
    old=$(printf '%s' "$existing" | python3 -c "import json,sys; print(next((str(a['id']) for a in json.load(sys.stdin) if a['name']=='$name'),''))")
    [ -z "$old" ] || curl -sS -o /dev/null "${auth[@]}" -X DELETE "$API/repos/$REPO/releases/assets/$old"
    code=$(curl -sS -o "$RESP" -w '%{http_code}' "${auth[@]}" -H "Content-Type: application/octet-stream" \
        --data-binary @"$f" "$UPLOADS/repos/$REPO/releases/$RELEASE_ID/assets?name=$name")
    [ "$code" = "201" ] || { echo "Upload of $name failed (HTTP $code)" >&2; cat "$RESP" >&2; exit 1; }
    echo "Uploaded $name"
done

echo "GitHub Release ready: ${HTML_URL:-https://github.com/$REPO/releases/tag/$TAG}"
