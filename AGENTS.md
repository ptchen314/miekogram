## Merge and Release Workflow

- Create a dedicated branch from `main`, fetch and merge `nekogram/main`, preserve fork behavior/package identity, and synchronize submodules. Keep submodule updates in the merge commit; commit fork patches separately.
- Prefer building on `ssh bob` in `/root/src/miekogram`. Preserve existing remote changes; use an isolated worktree when needed. Transfer via SSH without pushing to GitHub unless explicitly approved.
- Build signed release APKs and smoke-test affected flows on an AVD. Use existing unread messages for notification checks without marking them read; send messages or write cloud settings only with permission. Remove temporary smoke tooling.
- After verification and when requested, commit the patches and fast-forward local `main`. Do not push or publish without explicit approval.
- Download the final arm64-v8a and universal APKs to the user's Downloads folder and verify their hashes against the build host.
- Draft a Traditional Chinese changelog in the user's Downloads folder, following the release channel at `https://t.me/c/3929754594`. Separate Telegram, Nekogram, and Miekogram notes: include Telegram notes only for a new official blog post; use `https://t.me/NekoUpdates` and source changes for user-facing Nekogram notes. Do not attribute inherited Telegram changes to Nekogram.
- Write changelog notes in plain, user-facing language: describe changes only, not unchanged behavior or technical implementation details. Keep the Miekogram section limited to new custom changes; omit follow-up maintenance to existing features, such as sync translations.
