#!/usr/bin/env bash
# Adapted from .github/scripts/resolve-release-version.sh of Taffy (https://github.com/alazso/taffy) at v0.4.21.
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
# Resolves the version and the tag of a run of the Release workflow, in the root of the checkout.
#
# Reads the version line of gradle.properties and these variables:
#   EVENT_NAME        push for a tag push, anything else for a manual run
#   DRY_RUN           true for a manual run that builds and does not create a release
#   GITHUB_REF_NAME   the pushed tag, read on a push only
#   GITHUB_OUTPUT     the file that receives the lines version=<version>, tag=<tag> and prerelease=<true|false>
#
# Exits 1 and writes nothing to GITHUB_OUTPUT when gradle.properties has no version, when the version holds a
# space or a tab, when the version ends in -SNAPSHOT in any letter case outside a dry run, when the pushed tag
# is not v<version>, and when a manual run that creates a release finds no tag v<version> or finds it on a
# commit other than HEAD. Gradle keeps a space or a tab at the end of the version. The manual run reads the
# tags of the checkout, so the checkout fetches them.
#
# prerelease is true for a 0.x version and for a version with a pre-release suffix such as 1.0.0-beta.1.
set -euo pipefail
GRADLE_VERSION="$(sed -n 's/^version=//p' gradle.properties | tr -d '\r')"
if [ -z "$GRADLE_VERSION" ]; then
  echo "Could not read version from gradle.properties" >&2
  exit 1
fi
if [[ "$GRADLE_VERSION" =~ [[:space:]] ]]; then
  echo "The version line of gradle.properties holds whitespace: [${GRADLE_VERSION}]. Remove it." >&2
  exit 1
fi
if [[ "${GRADLE_VERSION^^}" == *-SNAPSHOT ]] && [ "$DRY_RUN" != "true" ]; then
  echo "gradle.properties has the snapshot version ${GRADLE_VERSION}; set the release version before tagging." >&2
  exit 1
fi
if [ "$EVENT_NAME" = "push" ]; then
  TAG="${GITHUB_REF_NAME}"
  TAG_VERSION="${TAG#v}"
  if [ "$TAG_VERSION" != "$GRADLE_VERSION" ]; then
    echo "Tag $TAG (${TAG_VERSION}) does not match gradle.properties (${GRADLE_VERSION})" >&2
    exit 1
  fi
else
  TAG="v${GRADLE_VERSION}"
  if [ "$DRY_RUN" != "true" ]; then
    if ! TAG_COMMIT="$(git rev-parse -q --verify "refs/tags/${TAG}^{commit}")"; then
      echo "Tag $TAG does not exist; push it before releasing ${GRADLE_VERSION}." >&2
      exit 1
    fi
    if [ "$TAG_COMMIT" != "$(git rev-parse HEAD)" ]; then
      echo "Tag $TAG is at ${TAG_COMMIT}, not at the commit being built; run the workflow on the tag." >&2
      exit 1
    fi
  fi
fi
if [[ "$GRADLE_VERSION" == 0.* || "$GRADLE_VERSION" == *-* ]]; then
  PRERELEASE=true
else
  PRERELEASE=false
fi
{
  echo "version=${GRADLE_VERSION}"
  echo "tag=${TAG}"
  echo "prerelease=${PRERELEASE}"
} >> "$GITHUB_OUTPUT"
