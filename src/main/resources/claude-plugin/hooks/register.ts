import type { EngineInterface, Register } from 'claude-code'

/** A /rename as a worktree name: what EnterWorktree accepts ("UI test" -> "ui-test"). */
export const worktreeSlug = (title: string): string =>
  title.toLowerCase().replace(/[^a-z0-9._-]+/g, '-').replace(/-+/g, '-').replace(/^[-.]+|[-.]+$/g, '').slice(0, 64)

/** Store key prefix: one per old-path symlink, its value the id of the session that needs it. */
const LINK_KEY = 'worktreeLink:'

/** This session's id: its transcript's file name. */
async function sessionId($: EngineInterface): Promise<string> {
  return (await $.session.info()).transcriptPath.split(/[\\/]/).pop()!.replace(/\.jsonl$/, '')
}

/**
 * The ids of the sessions running now: Claude Code's registry (`<config>/sessions/<pid>.json`),
 * each entry kept while its pid is alive. A dead process can leave its entry behind.
 */
async function liveSessions($: EngineInterface): Promise<Set<string>> {
  const config = (await $.env.get('CLAUDE_CONFIG_DIR')) ?? `${await $.env.get('HOME')}/.claude`
  const live = new Set<string>()
  for (const f of await $.fs.list(`${config}/sessions`).catch(() => [])) {
    if (!f.name.endsWith('.json')) continue
    try {
      const j = JSON.parse(String(await $.fs.read(`${config}/sessions/${f.name}`))) as { pid?: number; sessionId?: string }
      if (j.sessionId && j.pid && (await $.process.run(['kill', '-0', String(j.pid)])).exitCode === 0) live.add(j.sessionId)
    } catch { /* half-written or unreadable: skip */ }
  }
  return live
}

/** Remove [path] if it is still a symlink (never a worktree that came back under that name), and its key. */
async function dropLink($: EngineInterface, path: string): Promise<void> {
  try { if ((await $.fs.stat(path)).isLink) await $.fs.remove(path) } catch { /* gone already */ }
  await $.store.delete(LINK_KEY + path)
}

/**
 * Remove the old-path symlinks whose session is gone: one that crashed never ran its
 * session.end. A leftover link would block a new worktree of that name and dangle once its
 * target is removed. Run at every session start; a running owner's link is kept.
 */
async function sweepLinks($: EngineInterface): Promise<void> {
  const keys = (await $.store.keys()).filter(k => k.startsWith(LINK_KEY))
  if (keys.length === 0) return
  const live = await liveSessions($)
  for (const key of keys) if (!live.has(String((await $.store.get(key)) ?? ''))) await dropLink($, key.slice(LINK_KEY.length))
}

/** Why a `$.tool.call` did not run: a refusal (`deny`) or the tool's own error (`isError`). */
function failed(r: object): string | null {
  if ('deny' in r && r.deny) return String(r.deny)
  if ('isError' in r && r.isError) return String(('text' in r && r.text) || ('result' in r && r.result) || 'failed').replace(/<\/?tool_use_error>/g, '').trim()
  return null
}

/**
 * Move the session's worktree to `.claude/worktrees/<name>` and its branch to `worktree-<name>`,
 * so the user's /rename names the worktree the way the IDE's own naming does (session name,
 * worktree and tab in step). The CLI holds the worktree's path, so it steps out (ExitWorktree
 * keep), git moves it, and it steps back in at the new path. Returns a line for the person.
 *
 * A session LAUNCHED inside the worktree (the IDE resumes worktree sessions there) keeps that
 * folder as its project folder for good: its hooks run `$CLAUDE_PROJECT_DIR/...`, which nothing
 * can change mid-session. The old path is left as a symlink to the new folder, recorded in
 * [links] and removed when the session ends.
 */
async function renameWorktree($: EngineInterface, name: string, links: Set<string>, launch: string): Promise<string | null> {
  const cwd = await $.session.cwd()
  const m = /^(.*)\/\.claude\/worktrees\/([^/]+)$/.exec(cwd)
  if (!m || !name) return null
  const [, main, old] = m
  if (old === name) return null
  const root = `${main}/.claude/worktrees/`
  const to = root + name
  if (await $.fs.exists(to)) return `Worktree not renamed: ${to} exists.`
  const branch = (await $.process.run(['git', 'branch', '--show-current'], { cwd })).stdout.trim()
  const renameBranch = branch === `worktree-${old}`
  if (renameBranch && (await $.process.run(['git', 'rev-parse', '--verify', '--quiet', `refs/heads/worktree-${name}`], { cwd: main })).exitCode === 0)
    return `Worktree not renamed: branch worktree-${name} exists.`
  // The worktree folder the session was launched in, if any: its pinned project folder.
  const pinned = launch.startsWith(root) ? root + launch.slice(root.length).split('/')[0] : null
  // A session started (or resumed) inside the worktree folder may have no worktree session to
  // exit: ExitWorktree fails, and /cd takes it to the main checkout instead.
  const out = await $.tool.call({ tool: 'ExitWorktree', action: 'keep' })
  if (failed(out)) {
    await $.command.run({ command: 'cd', args: main })
    if ((await $.session.cwd()) !== main) return 'Worktree not renamed: the session could not leave it.'
  }
  const moved = await $.process.run(['git', 'worktree', 'move', '--force', '--force', cwd, to], { cwd: main })
  const at = moved.exitCode === 0 ? to : cwd
  let note = moved.exitCode === 0 ? `Worktree renamed: ${name}` : `Worktree not renamed: ${moved.stderr.trim()}`
  if (moved.exitCode === 0 && renameBranch) {
    const b = await $.process.run(['git', 'branch', '-m', branch, `worktree-${name}`], { cwd: main })
    if (b.exitCode !== 0) note += ` (branch kept: ${b.stderr.trim()})`
  }
  if (moved.exitCode === 0 && pinned && (pinned === cwd || links.has(pinned))) {
    const ln = await $.process.run(['ln', '-sfn', to, pinned])
    if (ln.exitCode === 0) {
      links.add(pinned)
      await $.store.set(LINK_KEY + pinned, await sessionId($))
    }
    else note += ` (hooks may fail until restart: ${ln.stderr.trim()})`
  }
  const back = await $.tool.call({ tool: 'EnterWorktree', path: at })
  let lost = failed(back)
  if (lost) {
    await $.command.run({ command: 'cd', args: at })
    if ((await $.session.cwd()) === at) lost = null
  }
  note += lost ? `; re-enter ${at} by hand: ${lost}` : `, at ${at}`
  return note
}

// The IDE's model dropdown and its session naming, run INSIDE the session: typed into the
// terminal, /model drew its picker over the prompt box and /rename stashed the user's draft.
// The IDE writes one request at a time to $CLAUDITOR_STATUS_FILE.cmd ({ seq, kind, value });
// the answer goes to .cmd.done. `.hook` tells the IDE this route is live (an older CLI without
// mods never writes it, and the IDE keeps typing). Setting `model` also saves it as the user's
// default; the IDE puts the old default back once the answer lands.
export const register: Register = on => {
  // The user's /rename (typed, not the IDE's own: a plugin's $.command.run skips its own hooks)
  // also renames the worktree. The move waits until the session is idle (a command counts as
  // busy, and mid-turn the model may be running there); its note rides the next prompt.
  let pendingWorktree: string | null = null
  let worktreeNote: string | null = null
  const links = new Set<string>()
  /** The session's project folder at start: where it was launched (PWD is the IDE's own when it starts claude without a shell). */
  let launch = ''
  on('session.end', async ($, e, next) => {
    for (const l of links) await dropLink($, l)
    links.clear()
    return next(e)
  })
  on('command.run', { command: 'rename' }, async ($, e, next) => {
    const r = await next(e)
    if (/\/\.claude\/worktrees\/[^/]+$/.test(await $.session.cwd())) pendingWorktree = worktreeSlug(e.args)
    return r
  })
  on('prompt.submit', async ($, e, next) => {
    if (!worktreeNote) return next(e)
    const note = worktreeNote
    worktreeNote = null
    return next({ ...e, context: [...(e.context ?? []), note] })
  })

  on('session.start', async ($, e, next) => {
    const r = await next(e)
    launch = (await $.session.root()) || ((await $.env.get('PWD')) ?? '')
    sweepLinks($).catch(() => {})
    $.clock.every(1000, async () => {
      const status = (await $.session.info()).state?.status
      if (pendingWorktree === null || status === 'busy' || status === 'waiting') return
      const name = pendingWorktree
      pendingWorktree = null
      const note = await renameWorktree($, name, links, launch)
      if (!note) return
      await $.ui.toast(note)
      worktreeNote = `The user's /rename moved this session's worktree. ${note}. Use the new path from here on.`
    })
    const base = await $.env.get('CLAUDITOR_STATUS_FILE')
    if (!base) return r
    const cmd = `${base}.cmd`
    let seen: unknown = null
    let busy = false
    $.clock.every(250, async () => {
      if (busy || !(await $.fs.exists(cmd))) return
      busy = true
      try {
        const req = JSON.parse(await $.fs.read(cmd)) as { seq: unknown; kind: string; value: string }
        if (req.seq === seen) return
        seen = req.seq
        let ok = false
        let error = ''
        try {
          if (req.kind === 'model') {
            const { deny } = await $.config.set({ key: 'model', value: req.value })
            ok = !deny
            if (deny) error = String(deny)
          } else if (req.kind === 'rename') {
            await $.command.run({ command: 'rename', args: req.value })
            ok = true
          } else error = `unknown kind ${req.kind}`
        } catch (err) {
          error = String(err)
        }
        await $.fs.write(`${cmd}.done`, JSON.stringify({ seq: req.seq, ok, error }))
      } catch {
        // a half-written request: read again next tick
      } finally {
        busy = false
      }
    })
    await $.fs.write(`${base}.hook`, '1')
    return r
  })
}
