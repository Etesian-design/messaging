#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# Fetches the upstream sources named in upstream.lock into work/<name>, each at its pinned commit, and applies
# patches/<name>/*.patch to it in order. Safe to run again: a source already fetched is not fetched again, and its
# files are put back to the pinned commit before the patches are applied, so the result is always the same.
# CHANGES MADE BY HAND IN work/ ARE LOST: keep them as a patch first (git -C work/<name> diff).
# Stops with an error, naming the patch, when one does not apply.
#   tools/fetch.sh            fetch and patch
#   tools/fetch.sh --check    only say whether every patch applies; the files in work/ are left as they are
set -euo pipefail
# In a hook git names the repository it works for (GIT_DIR in a worktree), and `git -C` obeys: without this line the hook's
# run of this script writes upstream's address into our own repository.
unset $(git rev-parse --local-env-vars)
HERE="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$HERE/work"
CHECK=""; [ "${1:-}" = --check ] && CHECK=1
export GIT_TERMINAL_PROMPT=0       # public repositories only: a wrong address fails at once instead of asking
mkdir -p "$WORK"
while read -r name commit url only; do
    case "$name" in ''|'#'*) continue;; esac
    dir="$WORK/$name"
    g() { git -C "$dir" -c advice.detachedHead=false "$@"; }
    [ -d "$dir/.git" ] || git init -q "$dir"
    if ! g cat-file -e "$commit^{commit}" 2>/dev/null; then
        echo "fetching $name at ${commit:0:12} from $url"
        filter=()
        if [ -n "$only" ]; then
            # one folder of a large repository: its other files are neither fetched nor checked out
            g sparse-checkout set --no-cone "/$only/"
            g config remote.origin.url "$url"; g config remote.origin.promisor true
            g config remote.origin.partialclonefilter blob:none
            filter=(--filter=blob:none)
        fi
        ok=""
        for try in 1 2 3; do
            if g fetch -q --no-tags --depth=1 "${filter[@]}" "$url" "$commit"; then ok=1; break; fi
            echo "fetch of $name failed (try $try of 3)" >&2
            [ "$try" = 3 ] || sleep $((try * 10))
        done
        [ -n "$ok" ] || { echo "can't fetch $name from $url" >&2; exit 1; }
    fi
    if [ -n "$CHECK" ]; then
        idx=$(mktemp); trap 'rm -f "$idx"' EXIT
        GIT_INDEX_FILE=$idx g read-tree "$commit"
        apply() { GIT_INDEX_FILE=$idx g apply --cached --whitespace=nowarn "$1"; }
    else
        # back to the pinned commit: drops the patches applied before, and the files they added
        g checkout -q -f "$commit"
        g clean -q -fd
        apply() { g apply --whitespace=nowarn "$1"; }
    fi
    for p in "$HERE/patches/$name"/*.patch; do
        [ -f "$p" ] || continue
        if apply "$p"; then
            echo "${CHECK:+would be }applied: patches/$name/$(basename "$p")"
        else
            echo "DOES NOT APPLY: patches/$name/$(basename "$p") on $name at ${commit:0:12}" >&2
            exit 1
        fi
    done
done < "$HERE/upstream.lock"
[ -n "$CHECK" ] && echo "every patch applies" || echo "sources are ready in work/"
