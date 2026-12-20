#!/usr/bin/env bash
# Points git at the tracked hooks in .githooks/. Run once per clone; every worktree shares the setting.
set -euo pipefail
cd "$(git -C "$(dirname "${BASH_SOURCE[0]}")" rev-parse --show-toplevel)"
git config core.hooksPath .githooks
echo "Git hooks enabled from .githooks/ (commit-msg, pre-commit)."
