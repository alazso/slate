#!/usr/bin/env bash
# Adapted from .github/scripts/release-published.sh of Taffy (https://github.com/alazso/taffy) at v0.4.21.
#
# Copyright (c) 2026 Alazso
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.
#
# Tells the Release workflow whether the GitHub Release of a tag exists.
#
# Reads these variables:
#   TAG                 the tag of the release
#   GITHUB_REPOSITORY   the repository, as <owner>/<name>
#   GITHUB_OUTPUT       the file that receives the line skip=true or skip=false
#   GH_TOKEN            the token gh sends
#
# Asks the GraphQL API for the release of the tag in one request: skip=true when the answer has a release and
# skip=false when it has none. Exits 1 and writes nothing to GITHUB_OUTPUT when gh fails or prints anything
# else, so a rate limit, a server error and a refused token are not read as a missing release.
set -euo pipefail
QUERY='query($owner: String!, $name: String!, $tag: String!) {
  repository(owner: $owner, name: $name) { release(tagName: $tag) { tagName } }
}'
if ! ANSWER="$(gh api graphql -f owner="${GITHUB_REPOSITORY%%/*}" -f name="${GITHUB_REPOSITORY#*/}" \
  -f tag="$TAG" -f query="$QUERY" --jq '.data.repository.release != null')"; then
  echo "Could not ask GitHub whether the release $TAG exists; run the workflow again." >&2
  exit 1
fi
case "$(printf '%s' "$ANSWER" | tr -d '[:space:]')" in
  true)
    echo "Release $TAG is already published; skipping."
    echo "skip=true" >> "$GITHUB_OUTPUT"
    ;;
  false)
    echo "skip=false" >> "$GITHUB_OUTPUT"
    ;;
  *)
    echo "GitHub gave no yes or no for the release $TAG: $ANSWER" >&2
    exit 1
    ;;
esac
