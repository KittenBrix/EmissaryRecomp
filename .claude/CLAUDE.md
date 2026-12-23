# Project notes for Claude

These notes live only on the `claude-notes` branch. `.claude/` is ignored everywhere else,
so work branches and PRs never carry them. Don't check `claude-notes` out to work on it:
git deletes its tracked `.claude/` files when you switch away. Instead:

- **Load the notes** onto whatever branch you're on (they stay, being ignored):
  `git restore --source=claude-notes --worktree -- .claude`
- **Save note changes** back to `claude-notes` without leaving your branch:
  ```
  git worktree add ../notes-tmp claude-notes && rm -rf ../notes-tmp/.claude && cp -R .claude ../notes-tmp/ \
    && git -C ../notes-tmp add -fA .claude && git -C ../notes-tmp commit -m "Update Claude notes" \
    ; git worktree remove --force ../notes-tmp
  ```
  then push `claude-notes`.

They cover EmissaryRecomp, brawlonline.net and its Dolphin code: the iOS port, the Tauri launcher,
controller UI, shading packs and test recipes. Read a linked file in `.claude/memory/`
when its topic comes up.

@memory/MEMORY.md
