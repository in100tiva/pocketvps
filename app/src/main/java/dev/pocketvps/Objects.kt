package dev.pocketvps

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

private val NAME = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]*")

fun randomHex(bytes: Int = 32) = ByteArray(bytes).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

/** Docker `filters` query param: {"label":["a=b"]} or {"label":{"a=b":true}} → key → values. */
fun parseFilters(raw: String?): Map<String, List<String>> {
    if (raw.isNullOrBlank()) return emptyMap()
    val j = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
    return j.keys().asSequence().associateWith { k ->
        when (val v = j.get(k)) {
            is JSONArray -> v.strings()
            is JSONObject -> v.keys().asSequence().filter { v.optBoolean(it, true) }.toList()
            else -> listOf(v.toString())
        }
    }
}

/** Every wanted "key" or "key=value" must be present in [labels]. */
fun labelsMatch(labels: JSONObject?, wanted: List<String>): Boolean = wanted.all { w ->
    val k = w.substringBefore('='); val l = labels ?: return false
    l.has(k) && (!w.contains('=') || l.optString(k) == w.substringAfter('='))
}

fun JSONObject?.toStringMap(): Map<String, String> = if (this == null) emptyMap() else keys().asSequence().associateWith { optString(it) }

/** Container/volume/network events for `docker events` and compose's watcher. */
object Events {
    private val subs = CopyOnWriteArrayList<LinkedBlockingQueue<JSONObject>>()

    fun subscribe() = LinkedBlockingQueue<JSONObject>().also { subs.add(it) }
    fun unsubscribe(q: LinkedBlockingQueue<JSONObject>) { subs.remove(q) }

    fun emit(type: String, action: String, id: String, attrs: Map<String, String>) {
        if (subs.isEmpty()) return
        val now = System.currentTimeMillis()
        val e = JSONObject().put("Type", type).put("Action", action).put("scope", "local").put("time", now / 1000).put("timeNano", now * 1_000_000)
            .put("Actor", JSONObject().put("ID", id).put("Attributes", JSONObject(attrs)))
        if (type == "container") e.put("status", action).put("id", id).put("from", attrs["image"].orEmpty())
        subs.forEach { it.offer(e) }
    }

    fun container(action: String, c: JSONObject, extra: Map<String, String> = emptyMap()) =
        emit("container", action, c.getString("Id"), c.optJSONObject("Labels").toStringMap() + mapOf("name" to c.getString("Name"), "image" to c.getString("Image")) + extra)

    fun matches(e: JSONObject, f: Map<String, List<String>>): Boolean {
        val actor = e.getJSONObject("Actor"); val attrs = actor.getJSONObject("Attributes")
        f["type"]?.let { if (e.getString("Type") !in it) return false }
        f["event"]?.let { if (e.getString("Action") !in it) return false }
        f["container"]?.let { v -> if (e.getString("Type") != "container" || v.none { actor.getString("ID").startsWith(it) || attrs.optString("name") == it }) return false }
        f["label"]?.let { if (!labelsMatch(attrs, it)) return false }
        return true
    }
}

/** Named volumes: plain directories under engine/volumes/<name>/_data, bind-mounted by proot. */
object Volumes {
    private val dir get() = File(Engine.root, "volumes")

    fun list(): List<JSONObject> = dir.listFiles().orEmpty().mapNotNull { d -> File(d, "meta.json").takeIf { it.exists() }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() } }

    fun get(name: String): JSONObject? = File(File(dir, name), "meta.json").takeIf { NAME.matches(name) && it.exists() }?.let { JSONObject(it.readText()) }

    fun data(name: String) = File(File(dir, name), "_data")

    @Synchronized
    fun create(name: String?, labels: JSONObject?, anonymous: Boolean = false): JSONObject {
        val n = name?.takeIf { it.isNotEmpty() } ?: randomHex()
        if (!NAME.matches(n)) throw ApiError(400, "nome de volume inválido: $n")
        get(n)?.let { return it }
        val data = data(n).apply { mkdirs() }
        val v = JSONObject().put("Name", n).put("Driver", "local").put("Mountpoint", data.path).put("CreatedAt", Engine.now())
            .put("Labels", labels ?: JSONObject()).put("Scope", "local").put("Options", JSONObject()).put("Anonymous", anonymous)
        File(File(dir, n), "meta.json").writeText(v.toString())
        Events.emit("volume", "create", n, mapOf("driver" to "local"))
        return v
    }

    fun usedBy(name: String) = Engine.containers().filter { c -> c.optJSONArray("Mounts").objects().any { it.optString("Type") == "volume" && it.optString("Name") == name } }

    @Synchronized
    fun remove(name: String, force: Boolean) {
        get(name) ?: throw ApiError(404, "no such volume: $name")
        val users = usedBy(name)
        if (users.isNotEmpty() && !force) throw ApiError(409, "volume $name em uso por ${users.joinToString { it.getString("Name") }}")
        TarLayer.deleteTree(File(dir, name).toPath())
        Events.emit("volume", "destroy", name, mapOf("driver" to "local"))
    }

    fun summary(v: JSONObject) = JSONObject(v.toString()).apply { remove("Anonymous") }

    /** Docker copies the image's content at the mount point into a new, empty named volume. */
    fun copyUp(src: Path, dst: Path) {
        if (!Files.isDirectory(src, NOFOLLOW_LINKS)) return
        if (Files.list(dst).use { it.findAny().isPresent }) return
        copyTree(src, dst)
    }

    private fun copyTree(src: Path, dst: Path) {
        Files.list(src).use { s -> s.iterator().asSequence().toList() }.forEach { p ->
            val t = dst.resolve(p.fileName.toString())
            when {
                Files.isSymbolicLink(p) -> Files.createSymbolicLink(t, Files.readSymbolicLink(p))
                Files.isDirectory(p, NOFOLLOW_LINKS) -> { Files.createDirectories(t); copyTree(p, t) }
                Files.isRegularFile(p, NOFOLLOW_LINKS) -> Files.copy(p, t, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
            }
        }
    }
}

/**
 * Networks are bookkeeping only: every container shares the phone's network stack, so "DNS" is
 * /etc/hosts mapping the names/aliases of containers on the same network to 127.0.0.1.
 */
object Networks {
    private val dir get() = File(Engine.root, "networks")
    private val BUILTIN = listOf("bridge", "host", "none")

    private fun builtin(name: String) = JSONObject().put("Name", name).put("Id", Registry.sha256(name.toByteArray()))
        .put("Created", "2024-01-01T00:00:00Z").put("Scope", "local").put("Driver", if (name == "none") "null" else name)
        .put("Labels", JSONObject()).put("Options", JSONObject())

    fun list(): List<JSONObject> = BUILTIN.map(::builtin) + dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { runCatching { JSONObject(it.readText()) }.getOrNull() }

    fun find(idOrName: String): JSONObject? {
        val all = list()
        return all.firstOrNull { it.getString("Name") == idOrName } ?: all.firstOrNull { it.getString("Id") == idOrName }
            ?: all.filter { idOrName.length >= 3 && it.getString("Id").startsWith(idOrName) }.singleOrNull()
    }

    @Synchronized
    fun create(body: JSONObject): JSONObject {
        val name = body.optString("Name").ifEmpty { throw ApiError(400, "Name é obrigatório") }
        if (!NAME.matches(name)) throw ApiError(400, "nome de rede inválido: $name")
        if (find(name) != null) throw ApiError(409, "network with name $name already exists")
        val id = randomHex()
        dir.mkdirs()
        val n = JSONObject().put("Name", name).put("Id", id).put("Created", Engine.now()).put("Scope", "local")
            .put("Driver", body.optString("Driver").ifEmpty { "bridge" }).put("Labels", body.optJSONObject("Labels") ?: JSONObject())
            .put("Options", body.optJSONObject("Options") ?: JSONObject()).put("Attachable", body.optBoolean("Attachable"))
        File(dir, "$id.json").writeText(n.toString())
        Events.emit("network", "create", id, mapOf("name" to name, "type" to n.getString("Driver")))
        return n
    }

    @Synchronized
    fun remove(idOrName: String) {
        val n = find(idOrName) ?: throw ApiError(404, "network $idOrName not found")
        val name = n.getString("Name")
        if (name in BUILTIN) throw ApiError(403, "$name is a pre-defined network and cannot be removed")
        val users = Engine.containers().filter { it.optJSONObject("Networks")?.has(name) == true && Engine.isRunning(it.getString("Id")) }
        if (users.isNotEmpty()) throw ApiError(403, "rede $name tem containers rodando: ${users.joinToString { it.getString("Name") }}")
        File(dir, n.getString("Id") + ".json").delete()
        Events.emit("network", "destroy", n.getString("Id"), mapOf("name" to name, "type" to n.getString("Driver")))
    }

    fun inspect(n: JSONObject): JSONObject {
        val name = n.getString("Name")
        val members = JSONObject()
        Engine.containers().filter { it.optJSONObject("Networks")?.has(name) == true }.forEach {
            members.put(it.getString("Id"), JSONObject().put("Name", it.getString("Name")).put("IPv4Address", "127.0.0.1/8").put("IPv6Address", ""))
        }
        return JSONObject(n.toString()).put("EnableIPv6", false).put("Internal", false).put("Ingress", false).put("ConfigOnly", false)
            .put("IPAM", JSONObject().put("Driver", "default").put("Config", JSONArray()).put("Options", JSONObject())).put("Containers", members)
    }
}
