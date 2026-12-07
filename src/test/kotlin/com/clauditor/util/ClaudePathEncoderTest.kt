package com.clauditor.util

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ClaudePathEncoderTest {
    private val home = Files.createTempDirectory("oc-home")
    private val realHome = System.getProperty("user.home")
    private val repo = home.resolve("repo").toString()

    init { System.setProperty("user.home", home.toString()) }

    @AfterTest fun restore() { System.setProperty("user.home", realHome); home.toFile().deleteRecursively() }

    @Test
    fun `a renamed worktree's old path left as a symlink is not another worktree`() {
        val wts = Files.createDirectories(home.resolve("repo/.claude/worktrees"))
        Files.createDirectories(wts.resolve("ui-test"))
        Files.createSymbolicLink(wts.resolve("asset-hunt"), wts.resolve("ui-test"))
        assertEquals(listOf("ui-test"), ClaudePathEncoder.worktreeNames(repo))
    }

    @Test
    fun `transcript folders of worktrees are found whether or not the worktree is on disk`() {
        Files.createDirectories(home.resolve("repo/.claude/worktrees/ui-test"))
        val gone = ClaudePathEncoder.worktreeProjectDir(repo, "asset-hunt")
        val here = ClaudePathEncoder.worktreeProjectDir(repo, "ui-test")
        Files.createDirectories(gone)
        Files.createDirectories(here)
        Files.createDirectories(ClaudePathEncoder.projectDir(repo))  // the main checkout's: not a worktree's
        assertEquals(setOf(gone, here), ClaudePathEncoder.allWorktreeProjectDirs(repo).toSet())
    }

    @Test
    fun `folder names match Claude Code's on every OS`() {
        assertEquals("-Users-x-repo--claude-worktrees-ui-test", ClaudePathEncoder.fullEncode("/Users/x/repo/.claude/worktrees/ui-test"))
        assertEquals("C--Users-x-repo--claude-worktrees-ui-test", ClaudePathEncoder.fullEncode("C:\\Users\\x\\repo\\.claude\\worktrees\\ui-test"))
        assertEquals("-Users-x-props3d-r1", ClaudePathEncoder.fullEncode("/Users/x/props3d_r1"))
    }
}
