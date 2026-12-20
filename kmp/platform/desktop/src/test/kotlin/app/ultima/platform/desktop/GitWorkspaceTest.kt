package app.ultima.platform.desktop

import app.ultima.domain.*
import app.ultima.domain.ProjectOp.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class GitWorkspaceTest {
    private fun git(dir: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(dir.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(0, process.waitFor(), output)
        return output
    }

    private fun configure(dir: Path) {
        git(dir, "config", "user.name", "Test")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "commit.gpgsign", "false")
        git(dir, "config", "core.hooksPath", "/dev/null")
    }

    private class Client(val projects: DesktopProjects, val id: String) {
        suspend fun run(op: ProjectOp, arg: String = ""): ProjectGitReport {
            val request = ProjectRequest(op, id, arg)
            val payload = projects.page(request, remote = true).encode()
            assertTrue(payload.encodeToByteArray().size <= 1480)
            return ProjectGitReport.read(ProjectPage.decode(payload), request)
        }
        suspend fun run(action: ProjectGitAction, text: String = "") =
            run(action.op, action.argument + if (text.isEmpty()) "" else " $text")
    }

    private suspend fun client(dir: Path): Client {
        val workspace = Files.createDirectory(dir.resolveSibling("${dir.fileName}-workspace"))
        val projects = DesktopProjects(workspace, workspace)
        return Client(projects, projects.page(ProjectRequest(ProjectOp.IMPORT, argument = dir.toString()), false).rows.single().id)
    }

    private fun ProjectGitReport.action(op: ProjectOp) = actions.singleOrNull { it.op == op }
        ?: fail("Expected $op in $summary, got $actions")

    @Test
    fun twoComputersReviewStageCommitPublishAndFastForward() = runBlocking {
        val work = Files.createTempDirectory("ultima-git-workspace").toRealPath()
        try {
            val pc = work.resolve("pc")
            val mac = work.resolve("mac")
            git(work, "init", "--bare", "-b", "main", "origin.git")
            git(work, "clone", "origin.git", "pc")
            configure(pc)
            Files.writeString(pc.resolve("app"), "base")
            git(pc, "add", "app")
            git(pc, "commit", "-m", "base")
            git(pc, "push", "-u", "origin", "main")
            git(work, "clone", "origin.git", "mac")
            configure(mac)
            val one = client(pc)
            val two = client(mac)
            val base = assertNotNull(two.run(GIT_SYNC).link)
            assertEquals("Same commit", base.comparison(assertNotNull(one.run(GIT_SYNC).link)))
            val file = pc.resolve("-notes [1].txt")
            Files.writeString(file, "first")
            val preview = one.run(one.run(GIT_CHANGES).action(GIT_DIFF))
            assertContains(assertNotNull(preview.patch), "+first")
            Files.writeString(file, "second")
            assertContains(one.run(preview.action(GIT_STAGE)).summary, "expired")
            assertEquals("", git(pc, "diff", "--cached", "--name-only"))
            suspend fun stage(): ProjectGitReport {
                val review = one.run(one.run(GIT_CHANGES).action(GIT_DIFF))
                return one.run(review.action(GIT_STAGE))
            }
            val staged = stage()
            val unstage = one.run(staged.action(GIT_DIFF)).action(GIT_UNSTAGE)
            one.run(unstage)
            assertEquals("", git(pc, "diff", "--cached", "--name-only"))
            assertEquals("second", Files.readString(file))
            val commit = stage().action(GIT_COMMIT)
            Files.writeString(pc.resolve("app"), "not staged")
            val updated = one.run(GIT_CHANGES).action(GIT_COMMIT)
            assertContains(one.run(commit, "stale").summary, "expired")
            assertContains(one.run(updated, "Add notes").summary, "Committed")
            assertEquals("base", git(pc, "show", "HEAD:app"))
            assertEquals("second", git(pc, "show", "HEAD:-notes [1].txt"))
            val ahead = one.run(GIT_SYNC)
            assertEquals("Other computer is ahead", base.comparison(assertNotNull(ahead.link)))
            assertContains(one.run(ahead.action(GIT_PUSH)).summary, "Pushed")
            assertContains(one.run(ahead.action(GIT_PUSH)).summary, "expired")
            two.run(GIT_PULL, assertNotNull(two.run(GIT_FETCH).pull))
            assertEquals("second", Files.readString(mac.resolve("-notes [1].txt")))
            assertEquals("Same commit", assertNotNull(two.run(GIT_SYNC).link).comparison(assertNotNull(ahead.link)))
            assertTrue(one.run(GIT_BRANCHES).actions.isEmpty())
            two.run(two.run(GIT_BRANCHES).action(GIT_CREATE), "feature/ios")
            assertEquals("feature/ios", git(mac, "branch", "--show-current"))
            two.run(two.run(GIT_SYNC).action(GIT_PUSH))
            assertEquals("origin/feature/ios", git(mac, "rev-parse", "--abbrev-ref", "@{u}"))
            two.run(two.run(GIT_BRANCHES).action(GIT_SWITCH))
            assertEquals("main", git(mac, "branch", "--show-current"))
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun largeDiffAndChangedIndexRequireFreshReview() = runBlocking {
        val work = Files.createTempDirectory("ultima-git-preview").toRealPath()
        try {
            val repo = work.resolve("project")
            git(work, "init", "-b", "main", "project")
            configure(repo)
            val client = client(repo)
            val file = repo.resolve("song.txt")
            val body = "🎵 Soundtrack ".repeat(120)
            Files.writeString(file, body)
            var part = client.run(client.run(GIT_CHANGES).action(GIT_DIFF))
            var text = assertNotNull(part.patch)
            while (part.actions.any { it.op == GIT_DIFF }) {
                part = client.run(part.action(GIT_DIFF))
                text += assertNotNull(part.patch)
            }
            assertContains(text, body)
            val action = client.run(part.action(GIT_STAGE)).action(GIT_COMMIT)
            Files.writeString(file, "Changed since review")
            git(repo, "add", "song.txt")
            assertContains(client.run(action, "Outdated commit").summary, "expired")
            assertContains(git(repo, "status", "--porcelain"), "song.txt")
            val staged = client.run(client.run(GIT_CHANGES).action(GIT_DIFF))
            client.run(staged.action(GIT_UNSTAGE))
            assertEquals("Changed since review", Files.readString(file))
            assertEquals("", git(repo, "diff", "--cached", "--name-only"))
            repeat(30) { Files.writeString(repo.resolve("track-$it"), "audio") }
            val first = client.run(GIT_CHANGES)
            val second = client.run(first.action(GIT_CHANGES))
            assertTrue(first.actions.filter { it.op == GIT_DIFF }.none { a -> second.actions.any { it.label == a.label } })
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun conflictsBlockEditsAndSwitches() = runBlocking {
        val work = Files.createTempDirectory("ultima-git-conflict").toRealPath()
        try {
            val repo = work.resolve("project")
            git(work, "init", "-b", "main", "project")
            configure(repo)
            val client = client(repo)
            fun commit(text: String) {
                Files.writeString(repo.resolve("a"), text)
                git(repo, "add", "a")
                git(repo, "commit", "-m", text)
            }
            commit("base")
            git(repo, "switch", "-c", "one")
            commit("one")
            git(repo, "switch", "main")
            commit("two")
            val merge = ProcessBuilder("git", "merge", "--no-edit", "one").directory(repo.toFile()).start()
            assertEquals(1, merge.waitFor())
            val conflict = client.run(GIT_CHANGES)
            assertContains(conflict.summary, "Resolve conflicts")
            assertTrue(conflict.actions.none { it.op == GIT_COMMIT })
            assertTrue(client.run(GIT_BRANCHES).actions.isEmpty())
            assertContains(git(repo, "status", "--porcelain"), "UU a")
        } finally {
            work.toFile().deleteRecursively()
        }
    }

    @Test
    fun snapshotsUseRemoteIdentityAndDoNotSendCredentials() = runBlocking {
        val work = Files.createTempDirectory("ultima-git-link").toRealPath()
        try {
            val repo = work.resolve("project")
            git(work, "init", "-b", "main", "project")
            configure(repo)
            git(repo, "commit", "--allow-empty", "-m", "initial")
            val client = client(repo)
            git(repo, "remote", "add", "origin", "https://user:example@code.test/team/app.git")
            val report = client.run(GIT_SYNC)
            assertFalse(report.toString().contains("example"))
            val link = assertNotNull(report.link)
            git(repo, "remote", "set-url", "origin", "git@code.test:team/app.git")
            assertEquals(link, client.run(GIT_SYNC).link)
            git(repo, "remote", "set-url", "origin", "git@code.test:other/app.git")
            assertNotEquals(link.repository, client.run(GIT_SYNC).link?.repository)
            assertContains(client.run(report.action(GIT_PUSH)).summary, "expired")
            assertFalse(ProjectRequest(GIT_CREATE, client.id, "${client.id} --force").valid())
            assertFalse(ProjectRequest(GIT_COMMIT, client.id, "${client.id} first\nsecond").valid())
            assertFalse(ProjectRequest(GIT_DIFF, client.id, "../secret").valid())
        } finally {
            work.toFile().deleteRecursively()
        }
    }
}
