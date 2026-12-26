#!/usr/bin/env bash
# PreToolUse guard for file edits (AGENTS.md rules that are easy to miss):
#   1. Edits go into an isolated .worktrees/<task> checkout, never the primary checkout. Skipped in
#      Claude Code cloud sessions (already an isolated container) and when MM_ALLOW_PRIMARY_EDITS=1.
#   2. A module has exactly one migration (InitialCreate); a second one is refused.
#   3. The other runtimes' schema files are generated from that migration; editing one by hand is refused.
# Exit code 2 blocks the tool call and shows the message to Claude.
set -uo pipefail

input="$(cat)"
file="$(printf '%s' "$input" | grep -oE '"(file_path|notebook_path)"[[:space:]]*:[[:space:]]*"([^"\\]|\\.)*"' | head -n1 |
  sed -E 's/^"[a-z_]+"[[:space:]]*:[[:space:]]*"//; s/"$//; s/\\\\/\\/g')"
[ -z "$file" ] && exit 0

norm() { printf '%s' "$1" | tr '\\' '/' | sed -E 's#^([A-Za-z]):#/\L\1#; s#/+$##'; }
target="$(norm "$file")"
project="$(norm "${CLAUDE_PROJECT_DIR:-$PWD}")"

case "$target" in
  "$project"/*) ;;
  *) exit 0 ;; # Outside this repository: not ours to police.
esac
relative="${target#"$project"/}"

# 1. Primary checkout vs worktree.
if [ "${CLAUDE_CODE_REMOTE:-}" != "true" ] && [ "${MM_ALLOW_PRIMARY_EDITS:-}" != "1" ]; then
  git_dir="$(git -C "${CLAUDE_PROJECT_DIR:-$PWD}" rev-parse --absolute-git-dir 2>/dev/null || true)"
  common_dir="$(cd "${CLAUDE_PROJECT_DIR:-$PWD}" 2>/dev/null && cd "$(git rev-parse --git-common-dir 2>/dev/null)" 2>/dev/null && pwd -P || true)"
  if [ -n "$git_dir" ] && [ "$(norm "$git_dir")" = "$(norm "$common_dir")" ]; then
    case "$relative" in
      .worktrees/*) ;;
      *)
        echo "Blocked: $relative is in the primary checkout. Create a worktree first (AGENTS.md, 'Git workflow'):" >&2
        echo "  git worktree add -b feat/<task> .worktrees/<task> origin/main" >&2
        echo "and edit the file under .worktrees/<task>/. Set MM_ALLOW_PRIMARY_EDITS=1 only if the user asked to work in the primary checkout." >&2
        exit 2
        ;;
    esac
  fi
fi

# 2. One cumulative migration per module.
if [[ "$relative" =~ (^|/)runtimes/dotnet/src/Api/Modules/[^/]+/Database/Migrations/[^/]+\.cs$ ]] &&
  [[ ! "$relative" =~ (\.Designer\.cs|ModelSnapshot\.cs)$ ]] && [ ! -e "$target" ]; then
  existing="$(find "$(dirname "$target")" -maxdepth 1 -name '*.cs' ! -name '*.Designer.cs' ! -name '*ModelSnapshot.cs' 2>/dev/null | head -n1)"
  if [ -n "$existing" ]; then
    echo "Blocked: $(basename "$existing") already exists. Each module has exactly one migration: run 'dotnet run scripts/SyncRuntimeSchemas.cs -- --regenerate <Module>' to replace it (AGENTS.md, 'Schema changes')." >&2
    exit 2
  fi
fi

# 3. Generated schema files.
if [[ "$relative" =~ (^|/)runtimes/((go|rust|python)/.*/database/schema\.sql|(java|kotlin)/src/main/resources/db/[^/]+\.sql|typescript/.*/database/schema-sql\.ts)$ ]]; then
  echo "Blocked: $relative is generated from the .NET entities. Change those, then run 'dotnet run scripts/SyncRuntimeSchemas.cs -- --regenerate <Module>' (AGENTS.md, 'Schema changes')." >&2
  exit 2
fi

exit 0
