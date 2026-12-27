#!/usr/bin/env bash
# Use the workflow token so the merge does not queue a second build.
set -euo pipefail
test "$GITHUB_REF" = refs/heads/codex/next-batch
test "$SOURCE_SHA" = "$GITHUB_SHA"
test "$SOURCE_RUN" = "$GITHUB_RUN_ID"
repo="repos/$GITHUB_REPOSITORY"
owner=${GITHUB_REPOSITORY%/*}
prs=$(gh api "$repo/pulls?base=main&head=$owner:codex/next-batch&state=all&per_page=100")
pr=$(jq -er --arg sha "$SOURCE_SHA" --arg repo "$GITHUB_REPOSITORY" '
  [.[] | select(.head.repo.full_name==$repo and .head.sha==$sha and .base.ref=="main"
     and .head.ref=="codex/next-batch" and .draft==false and (.state=="open" or .merged_at!=null))]
  | if length==1 then .[0].number else error("Expected exactly one release PR") end' <<<"$prs")
tree=$(gh api "$repo/git/commits/$SOURCE_SHA" --jq .tree.sha)
if gh api "$repo/pulls/$pr" --jq .merged | grep -qx false; then
  base=$(gh api "$repo/branches/main" --jq .commit.sha)
  test "$(gh api "$repo/compare/$base...$SOURCE_SHA" --jq .status)" = ahead
  gh api --method PUT "$repo/pulls/$pr/merge" -f sha="$SOURCE_SHA" -f merge_method=merge --jq .merged | grep -qx true
fi
test "$(gh api "$repo/pulls/$pr" --jq .merged)" = true
test "$(gh api "$repo/commits/main" --jq .commit.tree.sha)" = "$tree"
