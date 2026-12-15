#!/usr/bin/env bash
set -euo pipefail
# Only this repository’s independent tag push may enter protected jobs.
test "${GITHUB_EVENT_NAME}" = push
test "${GITHUB_REPOSITORY}" = mio-kobo/mio-jetbrains
[[ "${RELEASE_TAG}" =~ ^jetbrains-V(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]
test "${GITHUB_REF}" = "refs/tags/${RELEASE_TAG}"
test "$(git rev-parse HEAD)" = "${GITHUB_SHA}"
git fetch --no-tags origin +refs/heads/main:refs/remotes/origin/main
tag_commit=$(git rev-parse "refs/tags/${RELEASE_TAG}^{commit}")
test "$(git rev-parse HEAD)" = "$tag_commit"
git merge-base --is-ancestor "$tag_commit" refs/remotes/origin/main || {
  echo '::error::Tag commit is not in the trusted main history'
  exit 1
}
