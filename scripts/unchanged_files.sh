#!/usr/bin/env bash
# Usage: unchanged_files.sh <checkout of the branch maven-repository, with its history>
#
# Fails if a commit ever changed or removed a published file. A ruleset keeps the branch's history,
# so such a commit cannot be hidden. The list of versions is the one thing that grows.
set -euo pipefail

changed="$(git -C "$1" log -m --no-renames --diff-filter=a --name-status --format='commit %h' -- \
  com ':(exclude)com/trustedrouter/trusted-router/maven-metadata.xml*')"
if [ -n "$changed" ]; then
  echo "A published file was changed or removed:"
  echo "$changed"
  exit 1
fi
