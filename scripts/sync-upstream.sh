#!/usr/bin/env bash
# Offers a new stable release of the base project as one pull request.
# Repeated runs change nothing. Problems are reported in one issue.
set -euo pipefail
cd "$(dirname "$0")/.."
upstream=EwenLoy/ByeByeDPI-x-tg
url=${UPSTREAM_URL:-https://github.com/$upstream}
branch=upstream-sync
title="Обновление базы: требуется внимание"

report() {
  echo "::warning::$1"
  local number
  number=$(gh issue list --state open --search "in:title \"$title\"" --json number,title --jq ".[] | select(.title==\"$title\") | .number" | head -1)
  if [ -z "$number" ]; then
    gh issue create --title "$title" --body "$1"
  elif ! gh issue view "$number" --json body,comments --jq '.body, .comments[].body' | grep -qF "$1"; then
    gh issue comment "$number" --body "$1"
  fi
}

# releases/latest never returns drafts and prereleases.
tag=${UPSTREAM_TAG:-$(gh api "repos/$upstream/releases/latest" --jq .tag_name 2>/dev/null || true)}
if [[ ! "$tag" =~ ^v[0-9][0-9A-Za-z._-]*$ ]]; then
  report "У $upstream не найден стабильный релиз."
  exit 0
fi
git fetch --quiet "$url" "+refs/tags/$tag:refs/upstream/$tag"
commit=$(git rev-parse "refs/upstream/$tag^{commit}")
date=$(git log -1 --format=%cs "$commit")

known=$(sed -n "s/^| \`$tag\` | \`\([0-9a-f]\{40\}\)\`.*/\1/p" UPSTREAM.md)
if [ -n "$known" ]; then
  [ "$known" = "$commit" ] || report "Тег $tag в исходном проекте перенесён: был $known, стал $commit. Автоматически он не подключается."
  echo "$tag is already integrated"
  exit 0
fi
if git merge-base --is-ancestor "$commit" HEAD; then
  echo "$tag is older than the current base"
  exit 0
fi
if git fetch --quiet origin "$branch" 2>/dev/null && git show FETCH_HEAD:UPSTREAM.md | grep -q "$commit"; then
  if [ -n "$(gh pr list --head "$branch" --state open --json number --jq '.[].number')" ]; then
    echo "$tag is already offered"
    exit 0
  fi
fi

git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
before=$(git rev-parse HEAD)
git switch --quiet -C "$branch"
git merge --no-commit --no-ff "$commit" || true
# Files that are entirely our own. The publishing workflow of the base stays out.
for file in README.md .github/FUNDING.yml .github/workflows/build.yml; do
  if git cat-file -e "$before:$file" 2>/dev/null; then git checkout "$before" -- "$file"; else git rm -qf --ignore-unmatch "$file"; fi
done
conflicts=$(git diff --name-only --diff-filter=U)
if [ -n "$conflicts" ]; then
  git merge --abort
  report "Релиз $tag ($commit) не объединяется автоматически. Конфликты:

$conflicts"
  exit 0
fi
git submodule update --init --recursive

name=$(sed -n 's/^versionName=//p' version.properties)
code=$(sed -n 's/^versionCode=//p' version.properties)
next="${name%.*}.$(( ${name##*.} + 1 ))"
printf 'versionName=%s\nversionCode=%s\n' "$next" "$((code + 1))" > version.properties
bash scripts/write-upstream.sh "$tag" "$commit" "$date"
{ printf '# Изменения\n\n## %s\n\n- База обновлена до ByeByeDPI x tg %s: https://github.com/%s/releases/tag/%s\n' "$next" "$tag" "$upstream" "$tag"; tail -n +2 CHANGELOG.md; } > CHANGELOG.new
mv CHANGELOG.new CHANGELOG.md
git add -A
git commit --quiet -m "Merge $upstream $tag"

# What the owner must look at before the merge.
sensitive=$(git diff --name-only "$before" HEAD | grep -E '^(\.github/|scripts/|gradle|build\.gradle|settings\.gradle|\.gitmodules|app/src/main/(cpp|jni|tglibs)/|app/src/main/cpp/byedpi$|app/src/main/jni/hev-socks5-tunnel$|app/src/main/AndroidManifest\.xml|app/proguard|third-party/)' || true)
if git diff -U0 "$before" HEAD -- app/build.gradle.kts | grep -E '^[+-][^+-]' | grep -qvE '^[+-] *version(Code|Name) = '; then
  sensitive+=$'\napp/build.gradle.kts'
fi

git push --quiet --force origin "$branch"
body="Стабильный релиз базы: https://github.com/$upstream/releases/tag/$tag
Коммит: \`$commit\`

Конфликтов нет. После слияния выйдет версия $next."
if [ -n "$sensitive" ]; then
  body+="

**Проверьте вручную** — изменены сборка, нативный код, разрешения или процессы:
\`\`\`
$sensitive
\`\`\`"
fi
number=$(gh pr list --head "$branch" --state open --json number --jq '.[0].number // empty')
if [ -n "$number" ]; then
  gh pr edit "$number" --title "База $tag" --body "$body"
elif ! gh pr create --base main --head "$branch" --title "База $tag" --body "$body"; then
  report "Ветка $branch с релизом $tag готова, но GitHub не разрешил создать pull request. Включите Settings → Actions → General → Allow GitHub Actions to create and approve pull requests."
  exit 0
fi

# Events of GITHUB_TOKEN do not start workflows, an explicit dispatch does.
gh workflow run verify.yml --ref "$branch"
[ "$AUTO_MERGE" = true ] && [ -z "$sensitive" ] || exit 0

head=$(git rev-parse HEAD)
for _ in $(seq 1 6); do
  sleep 10
  run=$(gh run list --workflow verify.yml --branch "$branch" --event workflow_dispatch --json databaseId,headSha --jq ".[] | select(.headSha==\"$head\") | .databaseId" | head -1)
  [ -n "$run" ] && break
done
if [ -z "$run" ] || ! gh run watch "$run" --exit-status --interval 30 > /dev/null; then
  report "Проверки для $tag не прошли. Последний выпуск не изменён."
  exit 0
fi
gh pr merge "$branch" --merge --match-head-commit "$head"
gh workflow run release.yml --ref main
