package dev.pocketvps

import org.json.JSONObject
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** docker cp support: container path → host path (rootfs or volume mount), Go-style stat, tar writer. */
object Archive {

    /** Resolves [path] (absolute in the container) honoring mounts; parents follow symlinks inside their root. */
    fun hostPath(mounts: List<JSONObject>, rootfs: Path, path: String): Path {
        val comps = TarLayer.components(path) ?: throw ApiError(400, "caminho inválido: $path")
        val m = mounts.map { it to (TarLayer.components(it.getString("Destination")) ?: emptyList()) }
            .filter { (_, d) -> d.isNotEmpty() && comps.size >= d.size && comps.subList(0, d.size) == d }
            .maxByOrNull { it.second.size }
        val (base, rest) = if (m != null) Paths.get(m.first.getString("Source")) to comps.drop(m.second.size) else rootfs to comps
        if (rest.isEmpty()) return base
        return TarLayer.resolveInRoot(base, rest.dropLast(1)).resolve(rest.last())
    }

    /** Go os.FileMode: permission bits plus ModeDir (1<<31) / ModeSymlink (1<<27). */
    fun goMode(p: Path): Long {
        var mode = permBits(p).toLong()
        if (Files.isSymbolicLink(p)) mode = mode or (1L shl 27)
        else if (Files.isDirectory(p, NOFOLLOW_LINKS)) mode = mode or (1L shl 31)
        return mode
    }

    /** Value of the X-Docker-Container-Path-Stat header (base64 JSON). */
    fun statHeader(p: Path, requested: String): String {
        if (!Files.exists(p, NOFOLLOW_LINKS)) throw ApiError(404, "Could not find the file $requested in container")
        val name = requested.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
        val j = JSONObject().put("name", name).put("size", if (Files.isRegularFile(p, NOFOLLOW_LINKS)) Files.size(p) else 0)
            .put("mode", goMode(p)).put("mtime", rfc3339(Files.getLastModifiedTime(p, NOFOLLOW_LINKS).toMillis()))
            .put("linkTarget", if (Files.isSymbolicLink(p)) Files.readSymbolicLink(p).toString() else "")
        return Base64.getEncoder().encodeToString(j.toString().toByteArray())
    }

    /** Writes [src] as a tar rooted at [name] (a file, a symlink, or a directory tree), then the end-of-archive. */
    fun write(out: OutputStream, src: Path, name: String) {
        entry(out, src, name)
        out.write(ByteArray(1024))
        out.flush()
    }

    private fun entry(out: OutputStream, p: Path, name: String) {
        val mtime = Files.getLastModifiedTime(p, NOFOLLOW_LINKS).toMillis() / 1000
        val mode = permBits(p)
        when {
            Files.isSymbolicLink(p) -> header(out, name, '2', 0, mode, mtime, Files.readSymbolicLink(p).toString())
            Files.isDirectory(p, NOFOLLOW_LINKS) -> {
                // "." (docker cp c:/dir/. dst) still needs "./" entries: the CLI rebases names starting with "./".
                header(out, "$name/", '5', 0, mode, mtime, "")
                Files.list(p).use { s -> s.iterator().asSequence().toList() }.sortedBy { it.fileName.toString() }
                    .forEach { entry(out, it, "$name/${it.fileName}") }
            }
            Files.isRegularFile(p, NOFOLLOW_LINKS) -> {
                val size = Files.size(p)
                header(out, name, '0', size, mode, mtime, "")
                var written = 0L
                Files.newInputStream(p).use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (written < size) { val n = input.read(buf, 0, minOf(buf.size.toLong(), size - written).toInt()); if (n < 0) break; out.write(buf, 0, n); written += n }
                }
                if (written < size) out.write(ByteArray((size - written).toInt())) // file shrank while copying: keep the archive valid
                out.write(ByteArray(((512 - size % 512) % 512).toInt()))
            }
            // sockets, fifos and devices are skipped, like a rootless tar would.
        }
    }

    /** ustar header; names/links that don't fit get a PAX extended header first. */
    fun header(out: OutputStream, name: String, type: Char, size: Long, mode: Int, mtime: Long, link: String) {
        if (name.toByteArray().size > 100 || link.toByteArray().size > 100) {
            val pax = buildString { append(paxRecord("path", name)); if (link.isNotEmpty()) append(paxRecord("linkpath", link)) }.toByteArray()
            out.write(rawHeader("PaxHeaders/" + name.takeLast(80), 'x', pax.size.toLong(), 0b110_100_100, mtime, ""))
            out.write(pax); out.write(ByteArray((512 - pax.size % 512) % 512))
        }
        out.write(rawHeader(name.take(100), type, size, mode, mtime, link.take(100)))
    }

    private fun rawHeader(name: String, type: Char, size: Long, mode: Int, mtime: Long, link: String): ByteArray {
        val h = ByteArray(512)
        fun put(s: String, off: Int, len: Int) { val b = s.toByteArray(); System.arraycopy(b, 0, h, off, minOf(b.size, len)) }
        fun octal(v: Long, off: Int, len: Int) = put(java.lang.Long.toOctalString(v).padStart(len - 1, '0') + "\u0000", off, len)
        put(name, 0, 100); octal(mode.toLong() and 0b111_111_111_111, 100, 8); octal(0, 108, 8); octal(0, 116, 8)
        octal(size, 124, 12); octal(mtime, 136, 12)
        h[156] = type.code.toByte(); put(link, 157, 100)
        put("ustar\u000000", 257, 8); put("root", 265, 32); put("root", 297, 32)
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        val sum = h.sumOf { it.toInt() and 0xff }
        put(java.lang.Integer.toOctalString(sum).padStart(6, '0') + "\u0000 ", 148, 8)
        return h
    }

    /** "<len> key=value\n" where len counts itself. */
    fun paxRecord(key: String, value: String): String {
        val body = " $key=$value\n"
        var len = body.toByteArray().size + 1
        while ((len.toString() + body).toByteArray().size != len) len = (len.toString() + body).toByteArray().size
        return len.toString() + body
    }

    private fun permBits(p: Path): Int = try {
        val perms = Files.getPosixFilePermissions(p, NOFOLLOW_LINKS)
        PosixFilePermission.values().foldIndexed(0) { i, acc, perm -> if (perm in perms) acc or (1 shl (8 - i)) else acc }
    } catch (_: UnsupportedOperationException) {
        if (Files.isDirectory(p, NOFOLLOW_LINKS)) 0b111_101_101 else 0b110_100_100
    }

    private fun rfc3339(ms: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
}
