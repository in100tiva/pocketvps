package dev.pocketvps

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream

/**
 * Applies OCI/Docker image layers (tar, optionally gzip) onto a rootfs directory.
 * Handles PAX/GNU long names, symlinks, hardlinks and whiteouts (.wh.*, .wh..wh..opq).
 * Every write is confined to [root]: ".." is rejected and symlinked parents are resolved inside root.
 */
object TarLayer {

    fun applyFile(layer: File, root: Path) {
        val raw = BufferedInputStream(layer.inputStream(), 1 shl 16)
        raw.mark(4)
        val magic = ByteArray(4).also { raw.read(it) }
        raw.reset()
        val stream: InputStream = when {
            magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> GZIPInputStream(raw, 1 shl 16)
            magic[0] == 0x28.toByte() && magic[1] == 0xb5.toByte() -> throw IOException("layer zstd ainda não suportada")
            else -> raw
        }
        stream.use { apply(it, root) }
    }

    fun apply(input: InputStream, root: Path) {
        Files.createDirectories(root)
        val header = ByteArray(512)
        var longName: String? = null
        var longLink: String? = null
        var paxPath: String? = null
        var paxLink: String? = null
        var paxSize: Long? = null
        while (true) {
            if (!readFully(input, header)) return
            if (header.all { it == 0.toByte() }) return
            val type = header[156].toInt().toChar()
            val size = paxSize ?: parseNumber(header, 124, 12)
            var name = paxPath ?: longName ?: headerName(header)
            val link = paxLink ?: longLink ?: cString(header, 157, 100)
            when (type) {
                'x' -> { parsePax(readBytes(input, size)).let { paxPath = it["path"]; paxLink = it["linkpath"]; paxSize = it["size"]?.toLong() }; continue }
                'g' -> { skip(input, size); continue }
                'L' -> { longName = cString(readBytes(input, size), 0, size.toInt()); continue }
                'K' -> { longLink = cString(readBytes(input, size), 0, size.toInt()); continue }
            }
            longName = null; longLink = null; paxPath = null; paxLink = null; paxSize = null
            val mode = parseNumber(header, 100, 8).toInt()
            val comps = components(name)
            if (comps == null) { skip(input, size); continue } // unsafe or root entry
            if (comps.isEmpty()) { skip(input, size); continue }
            val base = comps.last()
            val parent = resolveInRoot(root, comps.dropLast(1))
            if (base.startsWith(".wh.")) {
                if (base == ".wh..wh..opq") {
                    if (Files.isDirectory(parent, NOFOLLOW_LINKS)) Files.list(parent).use { s -> s.iterator().asSequence().toList() }.forEach(::deleteTree)
                } else deleteTree(parent.resolve(base.removePrefix(".wh.")))
                skip(input, size); continue
            }
            Files.createDirectories(parent)
            val target = parent.resolve(base)
            when (type) {
                '5' -> {
                    if (!Files.isDirectory(target, NOFOLLOW_LINKS)) { deleteTree(target); Files.createDirectory(target) }
                    chmod(target, mode or 0b111_000_000)
                }
                '0', '\u0000', '7' -> {
                    deleteTree(target)
                    Files.newOutputStream(target).use { copyN(input, it, size) }
                    chmod(target, mode or 0b110_000_000)
                    skipPadding(input, size)
                    continue
                }
                '2' -> { deleteTree(target); Files.createSymbolicLink(target, Paths.get(link)) }
                '1' -> {
                    val srcComps = components(link) ?: throw IOException("hardlink inseguro: $link")
                    val src = resolveInRoot(root, srcComps.dropLast(1)).resolve(srcComps.last())
                    deleteTree(target)
                    try { Files.createLink(target, src) } catch (e: Exception) { Files.copy(src, target, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING) }
                }
                // char/block devices and fifos are skipped: /dev comes from the host via proot bind.
            }
            skip(input, size)
        }
    }

    /** Splits a tar path into safe components; null if it tries to escape with "..". */
    fun components(path: String): List<String>? {
        val out = path.split('/').filter { it.isNotEmpty() && it != "." }
        return if (out.any { it == ".." }) null else out
    }

    /** Walks [comps] under [root], expanding symlinks as if [root] were "/", never leaving root. */
    fun resolveInRoot(root: Path, comps: List<String>, depth: Int = 0): Path {
        if (depth > 40) throw IOException("loop de symlinks")
        val stack = ArrayList<String>()
        for (c in comps) {
            if (c.isEmpty() || c == ".") continue
            if (c == "..") { if (stack.isNotEmpty()) stack.removeAt(stack.size - 1); continue }
            val candidate = join(root, stack).resolve(c)
            if (Files.isSymbolicLink(candidate)) {
                val t = Files.readSymbolicLink(candidate).toString().replace('\\', '/')
                val base = if (t.startsWith("/")) emptyList() else stack.toList()
                val resolved = resolveInRoot(root, base + t.split('/'), depth + 1)
                stack.clear()
                stack.addAll(root.relativize(resolved).toString().split(File.separatorChar).filter { it.isNotEmpty() })
            } else stack.add(c)
        }
        return join(root, stack)
    }

    private fun join(root: Path, parts: List<String>) = parts.fold(root) { p, s -> p.resolve(s) }

    fun deleteTree(p: Path) {
        if (!Files.exists(p, NOFOLLOW_LINKS)) return
        if (Files.isDirectory(p, NOFOLLOW_LINKS)) {
            chmod(p, 0b111_000_000)
            Files.list(p).use { s -> s.iterator().asSequence().toList() }.forEach(::deleteTree)
        }
        Files.delete(p)
    }

    private fun chmod(p: Path, mode: Int) {
        val perms = HashSet<PosixFilePermission>()
        val all = PosixFilePermission.values() // OWNER_READ..OTHERS_EXECUTE == bits 8..0
        for (i in all.indices) if (mode and (1 shl (8 - i)) != 0) perms.add(all[i])
        try { Files.setPosixFilePermissions(p, perms) } catch (_: UnsupportedOperationException) { }
    }

    private fun headerName(h: ByteArray): String {
        val name = cString(h, 0, 100)
        val isUstar = String(h, 257, 5, Charsets.US_ASCII) == "ustar"
        val prefix = if (isUstar) cString(h, 345, 155) else ""
        return if (prefix.isNotEmpty()) "$prefix/$name" else name
    }

    private fun cString(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && end < b.size && b[end] != 0.toByte()) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    /** Octal (space/NUL padded) or GNU base-256 when the high bit is set. */
    fun parseNumber(b: ByteArray, off: Int, len: Int): Long {
        if (b[off].toInt() and 0x80 != 0) {
            var v = (b[off].toLong() and 0x7f)
            for (i in off + 1 until off + len) v = (v shl 8) or (b[i].toLong() and 0xff)
            return v
        }
        var i = off
        while (i < off + len && (b[i] == ' '.code.toByte() || b[i] == 0.toByte())) i++
        var v = 0L
        while (i < off + len && b[i] in '0'.code.toByte()..'7'.code.toByte()) { v = v * 8 + (b[i] - '0'.code.toByte()); i++ }
        return v
    }

    fun parsePax(data: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        while (i < data.size) {
            val sp = (i until data.size).firstOrNull { data[it] == ' '.code.toByte() } ?: break
            val len = String(data, i, sp - i, Charsets.US_ASCII).trim().toIntOrNull() ?: break
            if (len <= 0 || i + len > data.size) break
            val rec = String(data, sp + 1, i + len - sp - 2, Charsets.UTF_8) // drop trailing '\n'
            val eq = rec.indexOf('=')
            if (eq > 0) out[rec.substring(0, eq)] = rec.substring(eq + 1)
            i += len
        }
        return out
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) { if (n == 0) return false; throw EOFException("tar truncado") }
            n += r
        }
        return true
    }

    private fun readBytes(input: InputStream, size: Long): ByteArray {
        if (size > 1 shl 20) throw IOException("cabeçalho tar grande demais")
        val b = ByteArray(size.toInt())
        if (size > 0 && !readFully(input, b)) throw EOFException("tar truncado")
        skipPadding(input, size)
        return b
    }

    private fun copyN(input: InputStream, out: java.io.OutputStream, size: Long) {
        val buf = ByteArray(1 shl 16)
        var left = size
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw EOFException("tar truncado")
            out.write(buf, 0, r); left -= r
        }
    }

    private fun skipPadding(input: InputStream, size: Long) = skipExact(input, (512 - size % 512) % 512)

    private fun skip(input: InputStream, size: Long) { skipExact(input, size); skipPadding(input, size) }

    private fun skipExact(input: InputStream, n: Long) {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw EOFException("tar truncado")
            left -= r
        }
    }
}
