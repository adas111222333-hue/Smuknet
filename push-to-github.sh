#!/usr/bin/env bash
# Creates github.com/<you>/smuknet and pushes this project (needs the GitHub CLI).
set -e
cd "$(dirname "$0")"
command -v gh >/dev/null || sudo pacman -S --needed --noconfirm github-cli
gh auth status >/dev/null 2>&1 || gh auth login
git add -A
git commit -qm "Update" 2>/dev/null || true
if git remote get-url origin >/dev/null 2>&1; then
    git push -u origin main
else
    gh repo create smuknet --public --source=. --remote=origin --push
fi
echo "Pushed. GitHub builds the APK under Actions → latest run → Artifacts."
