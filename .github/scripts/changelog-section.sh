#!/usr/bin/env bash
# Prints the CHANGELOG section of a version, the release notes of its GitHub Release.
#
# The section starts after the heading "## [<version>]", which may go on with " - <date>", and ends before the
# next "## " heading or the first link reference definition such as "[0.7.0]: https://...". Blank lines at
# its start and end are left out.
#
# Exits 1 when the changelog has no heading for the version or the section holds only blank lines. The
# section of the next release is headed "## [Unreleased]" until the release is prepared, so a release needs
# that heading renamed to "## [<version>] - <date>" first.
set -euo pipefail

if [ "$#" -ne 2 ]; then
  echo "usage: $0 <version> <changelog>" >&2
  exit 2
fi

version="$1"
changelog="$2"
if [ ! -f "$changelog" ]; then
  echo "$changelog does not exist." >&2
  exit 1
fi

# Both awk programs read their input to the end: an early exit would end the process writing to it with SIGPIPE,
# which pipefail turns into a failure.
section="$(awk -v heading="## [$version]" '
  { sub(/\r$/, "") }
  done { next }
  found && (/^## / || /^\[[^]]+\]: /) { done = 1; next }
  found { print; next }
  index($0, heading) == 1 {
    rest = substr($0, length(heading) + 1)
    if (rest == "" || rest ~ /^[ \t]/) { found = 1 }
  }
' "$changelog" | awk 'NF { started = 1 } started { lines[++n] = $0; if (NF) last = n } END { for (i = 1; i <= last; i++) print lines[i] }')"

if [ -z "$section" ]; then
  echo "$changelog has no section headed ## [$version], or it is empty; rename ## [Unreleased] to ## [$version] - <date>." >&2
  exit 1
fi

printf '%s\n' "$section"
