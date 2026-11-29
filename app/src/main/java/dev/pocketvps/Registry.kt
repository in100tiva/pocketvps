package dev.pocketvps

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.DigestInputStream
import java.security.MessageDigest

/** OCI Distribution client (pull only): token auth, multi-arch index, sha256-verified blobs. */
class Registry(private val arch: String, private val variant: String?) {

    class Manifest(val json: JSONObject, val digest: String)

    private val tokens = HashMap<String, String>()

    fun manifest(ref: ImageRef): Manifest {
        var m = getManifest(ref, ref.reference)
        if (m.json.has("manifests")) {
            val entries = m.json.getJSONArray("manifests").objects()
            val pick = entries.filter { val p = it.optJSONObject("platform"); p?.optString("os") == "linux" && p.optString("architecture") == arch }
                .maxByOrNull { variantScore(it.getJSONObject("platform").optString("variant", "")) }
                ?: throw IOException("imagem ${ref.display} não tem build linux/$arch. Disponíveis: " +
                    entries.mapNotNull { it.optJSONObject("platform") }.joinToString { "${it.optString("os")}/${it.optString("architecture")}" })
            m = getManifest(ref, pick.getString("digest"))
        }
        return m
    }

    private fun variantScore(v: String) = when {
        v == (variant ?: "") -> 3
        v.isEmpty() -> 2
        arch == "arm" && v in listOf("v6", "v5") -> 1
        else -> 0
    }

    private fun getManifest(ref: ImageRef, reference: String): Manifest {
        val conn = open(ref, "/v2/${ref.repository}/manifests/$reference", MANIFEST_TYPES)
        val body = conn.inputStream.use { it.readBytes() }
        val digest = conn.getHeaderField("Docker-Content-Digest") ?: "sha256:" + sha256(body)
        if (reference.startsWith("sha256:") && "sha256:" + sha256(body) != reference) throw IOException("digest do manifesto não confere")
        return Manifest(JSONObject(String(body, Charsets.UTF_8)), digest)
    }

    /** Downloads blob [digest] to [dest] (atomic rename), verifying sha256. */
    fun blob(ref: ImageRef, digest: String, dest: File, onBytes: (Long) -> Unit = {}) {
        if (dest.exists()) return
        val tmp = File(dest.path + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        val conn = open(ref, "/v2/${ref.repository}/blobs/$digest", "*/*")
        var total = 0L
        DigestInputStream(conn.inputStream, md).use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val r = input.read(buf); if (r < 0) break
                    out.write(buf, 0, r); total += r; onBytes(total)
                }
            }
        }
        val got = "sha256:" + md.digest().hex()
        if (got != digest) { tmp.delete(); throw IOException("sha256 não confere para $digest (recebido $got)") }
        if (!tmp.renameTo(dest)) throw IOException("falha ao gravar ${dest.name}")
    }

    fun blobJson(ref: ImageRef, digest: String): JSONObject {
        val conn = open(ref, "/v2/${ref.repository}/blobs/$digest", "*/*")
        val body = conn.inputStream.use { it.readBytes() }
        if ("sha256:" + sha256(body) != digest) throw IOException("sha256 do config não confere")
        return JSONObject(String(body, Charsets.UTF_8))
    }

    /** GET with bearer-token challenge (RFC 6750) and manual redirects (auth header never sent to CDNs). */
    private fun open(ref: ImageRef, path: String, accept: String): HttpURLConnection {
        val scope = "repository:${ref.repository}:pull"
        var url = URL(ref.registryUrl + path)
        var authed = false
        repeat(8) {
            val c = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000; readTimeout = 60_000
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "pocketvps/0.1")
                if (url.host == URL(ref.registryUrl).host) tokens[ref.registry + scope]?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
            when (val code = c.responseCode) {
                in 200..299 -> return c
                301, 302, 303, 307, 308 -> { url = URL(url, c.getHeaderField("Location")); c.disconnect() }
                401 -> {
                    if (authed) throw IOException("acesso negado a ${ref.display} (imagem privada?)")
                    tokens[ref.registry + scope] = fetchToken(c.getHeaderField("WWW-Authenticate") ?: throw IOException("401 sem desafio"), scope)
                    authed = true; c.disconnect()
                }
                404 -> throw IOException("não encontrado: ${ref.display}")
                429 -> throw IOException("limite de downloads do registry atingido (429); tente mais tarde")
                else -> throw IOException("registry respondeu HTTP $code em $path")
            }
        }
        throw IOException("redirecionamentos demais")
    }

    private fun fetchToken(challenge: String, scope: String): String {
        val params = Regex("(\\w+)=\"([^\"]*)\"").findAll(challenge).associate { it.groupValues[1] to it.groupValues[2] }
        val realm = params["realm"] ?: throw IOException("desafio sem realm")
        val q = buildString {
            append(realm).append(if (realm.contains('?')) '&' else '?')
            params["service"]?.let { append("service=").append(URLEncoder.encode(it, "UTF-8")).append('&') }
            append("scope=").append(URLEncoder.encode(params["scope"] ?: scope, "UTF-8"))
        }
        val c = URL(q).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 30_000
        if (c.responseCode != 200) throw IOException("falha ao obter token (HTTP ${c.responseCode})")
        val j = JSONObject(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
        return j.optString("token").ifEmpty { j.optString("access_token") }.ifEmpty { throw IOException("token vazio") }
    }

    companion object {
        const val MANIFEST_TYPES = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, " +
            "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"

        fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).hex()
        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}

fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
fun List<String>.toJson() = JSONArray(this)
