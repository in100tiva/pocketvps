package dev.pocketvps

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class CoreTest {

    @Test fun parsesImageRefs() {
        assertEquals(ImageRef("docker.io", "library/alpine", "latest"), ImageRef.parse("alpine"))
        assertEquals(ImageRef("docker.io", "library/nginx", "1.27-alpine"), ImageRef.parse("nginx:1.27-alpine"))
        assertEquals(ImageRef("docker.io", "bitnami/redis", "7"), ImageRef.parse("docker.io/bitnami/redis:7"))
        assertEquals(ImageRef("ghcr.io", "owner/app", "v1"), ImageRef.parse("ghcr.io/owner/app:v1"))
        assertEquals(ImageRef("localhost:5000", "x", "latest"), ImageRef.parse("localhost:5000/x"))
        val d = "sha256:" + "a".repeat(64)
        assertEquals(d, ImageRef.parse("alpine@$d").reference)
        assertEquals("alpine:latest", ImageRef.parse("docker.io/library/alpine").display)
        assertEquals("ghcr.io/owner/app:v1", ImageRef.parse("ghcr.io/owner/app:v1").display)
        listOf("", "UPPER", "a/../b", "alpine:bad tag").forEach { bad ->
            assertTrue("deveria rejeitar '$bad'", runCatching { ImageRef.parse(bad) }.isFailure)
        }
    }

    @Test fun filtersAndLabels() {
        val f = parseFilters("""{"label":{"com.docker.compose.project=demo":true,"x":true},"name":["web"]}""")
        assertEquals(listOf("com.docker.compose.project=demo", "x"), f["label"]!!.sorted())
        assertEquals(listOf("web"), f["name"])
        assertEquals(emptyMap<String, List<String>>(), parseFilters(null))
        val labels = org.json.JSONObject().put("com.docker.compose.project", "demo").put("x", "1")
        assertTrue(labelsMatch(labels, f["label"]!!))
        assertFalse(labelsMatch(labels, listOf("com.docker.compose.project=other")))
        assertFalse(labelsMatch(labels, listOf("missing")))
        assertFalse(labelsMatch(null, listOf("x")))
        assertTrue(labelsMatch(null, emptyList()))
    }

    @Test fun archiveRoundTrip() {
        val src = Files.createTempDirectory("pv-src")
        val long = "x".repeat(120)
        Files.createDirectories(src.resolve("app/sub"))
        Files.write(src.resolve("app/a.txt"), "alpha".toByteArray())
        Files.write(src.resolve("app/sub/$long.txt"), ByteArray(70_000) { (it % 251).toByte() })
        val tar = ByteArrayOutputStream().also { Archive.write(it, src.resolve("app"), "app") }.toByteArray()
        assertEquals(0, tar.size % 512)
        val dst = Files.createTempDirectory("pv-dst")
        TarLayer.apply(ByteArrayInputStream(tar), dst)
        assertEquals("alpha", read(dst, "app/a.txt"))
        assertArrayEquals(Files.readAllBytes(src.resolve("app/sub/$long.txt")), Files.readAllBytes(dst.resolve("app/sub/$long.txt")))
        // "." = contents only (docker cp c:/dir/. dst)
        val dot = ByteArrayOutputStream().also { Archive.write(it, src.resolve("app"), ".") }.toByteArray()
        val dst2 = Files.createTempDirectory("pv-dot")
        TarLayer.apply(ByteArrayInputStream(dot), dst2)
        assertEquals("alpha", read(dst2, "a.txt"))
        listOf(src, dst, dst2).forEach(TarLayer::deleteTree)
    }

    @Test fun paxRecordCountsItsOwnLength() {
        listOf("a", "x".repeat(5), "y".repeat(93), "z".repeat(994)).forEach { v ->
            val r = Archive.paxRecord("path", v)
            assertEquals(r.toByteArray().size, r.substringBefore(' ').toInt())
            assertEquals(v, TarLayer.parsePax(r.toByteArray())["path"])
        }
    }

    @Test fun healthcheckTests() {
        assertEquals(listOf("curl", "-f", "x"), Engine.healthArgv(listOf("CMD", "curl", "-f", "x")))
        assertEquals(listOf("/bin/sh", "-c", "pg_isready -U app"), Engine.healthArgv(listOf("CMD-SHELL", "pg_isready -U app")))
        assertNull(Engine.healthArgv(listOf("NONE")))
        assertNull(Engine.healthArgv(emptyList()))
        assertNull(Engine.healthArgv(listOf("CMD")))
    }

    @Test fun dockerFrameHeader() {
        val f = dockerFrame(1, "hi\n".toByteArray(), 0, 3)
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0, 0, 0, 3, 'h'.code.toByte(), 'i'.code.toByte(), '\n'.code.toByte()), f)
    }

    @Test fun rejectsTraversal() {
        assertNull(TarLayer.components("../etc/passwd"))
        assertNull(TarLayer.components("a/../../x"))
        assertEquals(listOf("usr", "bin", "sh"), TarLayer.components("./usr//bin/sh"))
        assertEquals(emptyList<String>(), TarLayer.components("./"))
    }

    @Test fun parsesNumbersAndPax() {
        val h = ByteArray(512)
        "0000644 ".toByteArray().copyInto(h, 100)
        assertEquals(420L, TarLayer.parseNumber(h, 100, 8))
        val big = ByteArray(12); big[0] = 0x80.toByte(); big[11] = 5
        assertEquals(5L, TarLayer.parseNumber(big, 0, 12))
        val rec = "path=a/very/long/name.txt\n"
        val line = "${rec.length + 3} $rec"
        assertEquals("a/very/long/name.txt", TarLayer.parsePax(line.toByteArray())["path"])
    }

    @Test fun appliesLayersWithWhiteouts() {
        val root = Files.createTempDirectory("pv-root")
        val layer1 = tar(listOf(
            Entry("etc/", '5'), Entry("etc/os-release", '0', "ID=test\n"),
            Entry("old/", '5'), Entry("old/a", '0', "a"), Entry("keep/", '5'), Entry("keep/x", '0', "x"),
            Entry("long/" + "n".repeat(150), '0', "pax", pax = true),
            Entry("../escape", '0', "nope"),
        ))
        TarLayer.apply(ByteArrayInputStream(layer1), root)
        assertEquals("ID=test\n", read(root, "etc/os-release"))
        assertEquals("pax", read(root, "long/" + "n".repeat(150)))
        assertFalse(Files.exists(root.parent.resolve("escape")))

        val layer2 = tar(listOf(Entry("old/.wh.a", '0'), Entry("keep/.wh..wh..opq", '0'), Entry("keep/y", '0', "y")))
        TarLayer.apply(ByteArrayInputStream(layer2), root)
        assertFalse(Files.exists(root.resolve("old/a")))
        assertFalse(Files.exists(root.resolve("keep/x")))
        assertEquals("y", read(root, "keep/y"))
        TarLayer.deleteTree(root)
        assertFalse(Files.exists(root))
    }

    @Test fun symlinkedParentStaysInsideRoot() {
        val root = Files.createTempDirectory("pv-link")
        val ok = runCatching { Files.createSymbolicLink(root.resolve("evil"), Paths.get("/tmp")) }.isSuccess
        assumeTrue("sem permissão para criar symlink neste SO", ok)
        val resolved = TarLayer.resolveInRoot(root, listOf("evil", "file"))
        assertEquals(root.resolve("tmp").resolve("file"), resolved)
        Files.createSymbolicLink(root.resolve("up"), Paths.get("../../.."))
        assertEquals(root.resolve("x"), TarLayer.resolveInRoot(root, listOf("up", "x")))
        TarLayer.deleteTree(root)
    }

    // ---- tiny tar writer for tests ----
    private data class Entry(val name: String, val type: Char, val data: String = "", val pax: Boolean = false)

    private fun tar(entries: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            if (e.pax) {
                val rec = "path=${e.name}\n"
                var len = rec.length + 3
                if ("$len $rec".length != len) len = "$len $rec".length
                val body = "$len $rec".toByteArray()
                out.write(header("PaxHeader", 'x', body.size)); out.write(body); pad(out, body.size)
            }
            val bytes = e.data.toByteArray()
            out.write(header(if (e.pax) "short" else e.name, e.type, bytes.size)); out.write(bytes); pad(out, bytes.size)
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun header(name: String, type: Char, size: Int): ByteArray {
        val h = ByteArray(512)
        name.toByteArray().copyInto(h, 0)
        "0000644\u0000".toByteArray().copyInto(h, 100)
        String.format("%011o\u0000", size).toByteArray().copyInto(h, 124)
        h[156] = type.code.toByte()
        "ustar\u000000".toByteArray().copyInto(h, 257)
        return h
    }

    @Test fun memoryGuardKillsHeaviestHelperNotMains() {
        fun p(ppid: Int, name: String, mb: Long) = MemoryGuard.P(ppid, name, mb * 1024)
        // Tree seen on a phone: app 10 -> proot 11 -> cloudflared 12 (main); app -> proot 13 -> dsh 14 (main)
        // -> obscura proxy 15, and the agent's tool: timeout 16 -> node 17 -> chrome 18 (+19).
        val procs = mapOf(
            10 to p(1142, "dev.pocketvps", 100), 11 to p(10, "libproot.so", 3), 12 to p(11, "cloudflared", 20),
            13 to p(10, "libproot.so", 4), 14 to p(13, "node", 700), 15 to p(14, "node", 30),
            16 to p(14, "timeout", 1), 17 to p(16, "node", 100), 18 to p(17, "chrome", 120), 19 to p(18, "chrome", 60),
            20 to p(1, "node", 25),
        )
        assertEquals(listOf(16, 17, 18, 19), MemoryGuard.pickVictim(procs, 10))
        // Only small helpers left: kill nothing rather than a main process.
        assertNull(MemoryGuard.pickVictim(procs.filterKeys { it !in 16..19 }, 10))
        // A TTY exec runs under pvpty; its main (bash 22) stays protected, its child (vim 23) is a candidate.
        val tty = mapOf(10 to p(1142, "dev.pocketvps", 100), 21 to p(10, "libpvpty.so", 1), 22 to p(21, "libproot.so", 3),
            23 to p(22, "bash", 5), 24 to p(23, "node", 80))
        assertEquals(listOf(24), MemoryGuard.pickVictim(tty, 10))
    }

    private fun pad(out: ByteArrayOutputStream, size: Int) = out.write(ByteArray((512 - size % 512) % 512))
    private fun read(root: Path, p: String) = String(Files.readAllBytes(root.resolve(p)))
}
