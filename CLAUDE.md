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

## One-off cleanup — from 2026-12-08 (not before) to 2026-12-14, then delete this section

oc.80 moved the hook scripts to fixed paths (`$TMPDIR/clauditor-notify.sh`,
`clauditor-statusline.sh`). To keep sessions started before it alive, four old-named copies in
`$TMPDIR` were locked against deletion with `chflags uchg`. On or after 2026-12-08, if no running
`claude` process still has `--settings .../clauditor-settings-*` from before oc.80 was installed
(`ps -axo pid,lstart,command | grep clauditor-settings`), clean up without asking:
`chflags nouchg $TMPDIR/clauditor-*-[0-9]*.sh && rm $TMPDIR/clauditor-*-[0-9]*.sh`, then
delete this section and commit. Never touch the two fixed-name scripts. After 2026-12-14
delete the section regardless.
