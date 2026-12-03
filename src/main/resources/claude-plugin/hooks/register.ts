import type { EngineInterface, Register } from 'claude-code'

/** A /rename as a worktree name: what EnterWorktree accepts ("UI test" -> "ui-test"). */
export const worktreeSlug = (title: string): string =>
  title.toLowerCase().replace(/[^a-z0-9._-]+/g, '-').replace(/-+/g, '-').replace(/^[-.]+|[-.]+$/g, '').slice(0, 64)

/**
 * Move the session's worktree to `.claude/worktrees/<name>` and its branch to `worktree-<name>`,
 * so the user's /rename names the worktree the way the IDE's own naming does (session name,
 * worktree and tab in step). The CLI holds the worktree's path, so it steps out (ExitWorktree
 * keep), git moves it, and it steps back in at the new path. Returns a line for the person.
 */
async function renameWorktree($: EngineInterface, name: string): Promise<string | null> {
  const cwd = await $.session.cwd()
  const m = /^(.*)\/\.claude\/worktrees\/([^/]+)$/.exec(cwd)
  if (!m || !name) return null
  const [, main, old] = m
  if (old === name) return null
  const to = `${main}/.claude/worktrees/${name}`
  if (await $.fs.exists(to)) return `Worktree not renamed: ${to} exists.`
  const branch = (await $.process.run(['git', 'branch', '--show-current'], { cwd })).stdout.trim()
  const renameBranch = branch === `worktree-${old}`
  if (renameBranch && (await $.process.run(['git', 'rev-parse', '--verify', '--quiet', `refs/heads/worktree-${name}`], { cwd: main })).exitCode === 0)
    return `Worktree not renamed: branch worktree-${name} exists.`
  const out = await $.tool.call({ tool: 'ExitWorktree', action: 'keep' })
  if ('deny' in out && out.deny) return `Worktree not renamed: ${out.deny}`
  const moved = await $.process.run(['git', 'worktree', 'move', '--force', '--force', cwd, to], { cwd: main })
  const at = moved.exitCode === 0 ? to : cwd
  let note = moved.exitCode === 0 ? `Worktree renamed: ${name}` : `Worktree not renamed: ${moved.stderr.trim()}`
  if (moved.exitCode === 0 && renameBranch) {
    const b = await $.process.run(['git', 'branch', '-m', branch, `worktree-${name}`], { cwd: main })
    if (b.exitCode !== 0) note += ` (branch kept: ${b.stderr.trim()})`
  }
  const back = await $.tool.call({ tool: 'EnterWorktree', path: at })
  note += 'deny' in back && back.deny ? `; re-enter ${at} by hand: ${back.deny}` : `, at ${at}`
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
    $.clock.every(1000, async () => {
      const status = (await $.session.info()).state?.status
      if (pendingWorktree === null || status === 'busy' || status === 'waiting') return
      const name = pendingWorktree
      pendingWorktree = null
      const note = await renameWorktree($, name)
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
