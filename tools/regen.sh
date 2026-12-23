#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# Writes one patch again from the files in work/<name>, new files included:
#   tools/regen.sh messaging 0005-search-api.patch
# The patch becomes the difference between upstream with the patches before it (in file-name order) and work/<name>
# as it is with the patches after it taken off. So: run tools/fetch.sh, change the files, then write the patch the
# change belongs to (a new file name makes a new patch). Nothing in work/ is changed. Then run tools/fetch.sh --check.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
name=${1:?source, e.g. messaging}; patch=${2:?patch file name, e.g. 0005-search-api.patch}
[ "${patch%.patch}" != "$patch" ] && [ "$(basename "$patch")" = "$patch" ] || { echo "not a patch file name: $patch" >&2; exit 1; }
dir="$HERE/work/$name"; out="$HERE/patches/$name/$patch"
commit=$(awk -v n="$name" '$1 == n { print $2 }' "$HERE/upstream.lock")
[ -n "$commit" ] && [ -d "$dir/.git" ] || { echo "no source $name in work/: run tools/fetch.sh" >&2; exit 1; }
g() { git -C "$dir" "$@"; }
tmp=$(mktemp -d); trap 'rm -f "$tmp"/*; rmdir "$tmp"' EXIT

# upstream and the patches before this one
export GIT_INDEX_FILE="$tmp/before"
g read-tree "$commit"
after=()
for p in "$HERE/patches/$name"/*.patch; do
    [ -f "$p" ] || continue
    b=$(basename "$p")
    [ "$b" = "$patch" ] && continue
    if [[ "$b" < "$patch" ]]; then
        g apply --cached --whitespace=nowarn "$p" || { echo "DOES NOT APPLY: patches/$name/$b" >&2; exit 1; }
    else
        after=("$p" "${after[@]}")
    fi
done
before=$(g write-tree)

# work/ as it is, with the patches after this one taken off (the last first)
export GIT_INDEX_FILE="$tmp/now"
g read-tree "$commit"
g add -A
for p in "${after[@]}"; do
    g apply --cached -R --whitespace=nowarn "$p" ||
        { echo "can't take patches/$name/$(basename "$p") off work/$name: write that patch first, or by hand" >&2; exit 1; }
done
now=$(g write-tree)
unset GIT_INDEX_FILE

[ "$before" != "$now" ] || { echo "nothing in work/$name for $patch: the patches before it already give these files" >&2; exit 1; }
g diff --binary "$before" "$now" > "$out"
echo "wrote patches/$name/$patch ($(grep -c '^diff --git' "$out") files)"
