# Overclauditor — notes for Claude sessions

Fork of Clauditor (bdkent/clauditor, remote `upstream`) with the owner's changes; plugin id
`com.overclauditor`. Package names stay `com.clauditor` (internal only).

- **First thing in a session: run `tools/upstream-check.sh`.** It checks once a day and is
  silent otherwise. If it lists commits, follow `docs/upstream-updates.md` before other work.
  **Take them without asking** (owner, 2026-11-17): pick, merge, test and publish yourself; warn
  the owner first only when the update could disrupt their running sessions (a plugin reload
  that drops open session tabs, a changed storage file, a renamed setting).

- **Nothing user-specific in code.** Per-machine choices (buttons, summary source, status-line
  hiding) go in `~/.overclauditor/config.json` (`OverclauditorConfig`), documented in
  `docs/SETUP.md`; a new option goes in both. The owner's own config is that file on their machine.
- **Ship every change with `tools/publish-local.sh`**: bumps `-oc.N`, builds, writes
  `~/.overclauditor/repo/updatePlugins.xml`, commits the bump. Rider polls that file (custom
  plugin repository) and auto-updates; then `git push`.
- **Tests:** `./gradlew test` (runs in every publish and in CI). `./gradlew verifyPlugin
  -PverifyIde=/Applications/Rider.app` checks API compatibility against an installed IDE;
  without the flag, against the oldest supported build (CI does that). No `@ApiStatus.Internal`
  classes: the verifier lists them; find the public interface instead.
- JDK 21: `~/Library/Java/JavaVirtualMachines/openjdk-21.0.2` (the script sets JAVA_HOME).
- Push over SSH (`origin` is git@github.com): the `gh` token lacks `workflow` scope.
- Never kill a test `claude` process mid-start: three kills turn Claude Code's fullscreen
  renderer off (`fullscreenAutoDisabled` in `~/.claude.json`). Exit with `/exit`.
- A Kotlin top-level `val` between `@Service` and its class steals the annotation; the
  service then never registers and the Sessions pane comes up empty.
- **Tab titles are pinned** (`TitleStore`, `~/.overclauditor/titles.json`) and change only on
  /rename, a new CLI ai-title, a worktree change, or the session's first file write — the
  user wants them to change RARELY. Read the comment above `syncTitle` before adding a trigger.

## One-off cleanup — from 2026-12-13 (not before) to 2026-12-31, then delete this section

oc.82 moved the hook scripts from `$TMPDIR` (which macOS purges after three days unused) to the
IDE system folder's `overclauditor/scripts/`. Sessions started before it still call
`$TMPDIR/clauditor-notify.sh` and `clauditor-statusline.sh`, so both were locked with
`chflags uchg`. If no running `claude` process was started before oc.82 was installed
(`ps -axo pid,lstart,command | grep clauditor-settings`), clean up without asking:
`chflags nouchg $TMPDIR/clauditor-notify.sh $TMPDIR/clauditor-statusline.sh && rm` both, then
delete this section and commit. After 2026-12-31 delete the section regardless.
