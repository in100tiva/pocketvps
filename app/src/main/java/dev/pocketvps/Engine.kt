package dev.pocketvps

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class ApiError(val status: Int, message: String) : Exception(message)

/**
 * Container engine without kernel features: images are pulled with [Registry], each container gets its
 * own rootfs (layers applied by [TarLayer]) and runs under proot (ptrace) with a fake root user.
 * Network is the phone's own (host mode); there are no cgroups, so no CPU/memory limits.
 */
object Engine {
    private lateinit var app: Context
    lateinit var root: File; private set
    private val blobs get() = File(root, "blobs")
    private val imagesDir get() = File(root, "images")
    private val containersDir get() = File(root, "containers")
    private val running = ConcurrentHashMap<String, Running>()
    private val userStopped = ConcurrentHashMap.newKeySet<String>()
    @Volatile var listener: (() -> Unit)? = null

    private class Running(val proc: Proc, val stdin: OutputStream?)
    private val subs = ConcurrentHashMap<String, CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>>()
    private val exitLock = Object()
    private val exitSeq = HashMap<String, Int>() // guarded by exitLock
    private val lastExit = HashMap<String, Int>()
    val END = ByteArray(0)

    val abi: String get() = Build.SUPPORTED_ABIS.first()
    val arch: String get() = when (abi) { "arm64-v8a" -> "arm64"; "armeabi-v7a", "armeabi" -> "arm"; "x86_64" -> "amd64"; else -> "386" }
    private val variant: String? get() = when (arch) { "arm64" -> "v8"; "arm" -> "v7"; else -> null }

    @Synchronized
    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        root = File(app.filesDir, "engine")
        listOf(blobs, imagesDir, containersDir, File(root, "tmp")).forEach { it.mkdirs() }
        // Processes die with the app process, so any "running" state on disk is stale.
        containers().filter { it.getJSONObject("State").optBoolean("Running") }.forEach {
            setState(it, running = false, exitCode = 137)
        }
    }

    // ---------------- images ----------------

    fun images(): List<JSONObject> = imagesDir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { runCatching { JSONObject(it.readText()) }.getOrNull() }.sortedByDescending { it.optLong("Pulled") }

    fun findImage(name: String): JSONObject? {
        val all = images()
        runCatching { ImageRef.parse(name).display }.getOrNull()?.let { d -> all.firstOrNull { it.getJSONArray("RepoTags").strings().contains(d) }?.let { return it } }
        val hex = name.removePrefix("sha256:")
        if (hex.length >= 4 && hex.all { it in '0'..'9' || it in 'a'..'f' }) return all.singleOrNull { it.getString("Id").removePrefix("sha256:").startsWith(hex) }
        return null
    }

    fun pull(name: String, progress: (String) -> Unit): JSONObject {
        val ref = ImageRef.parse(name)
        val reg = Registry(arch, variant)
        progress("Resolvendo ${ref.display} (linux/$arch)")
        val manifest = reg.manifest(ref).json
        val configDigest = manifest.getJSONObject("config").getString("digest")
        val config = reg.blobJson(ref, configDigest)
        val layers = manifest.getJSONArray("layers").objects()
        var total = 0L
        layers.forEachIndexed { i, l ->
            val digest = l.getString("digest"); val size = l.optLong("size"); total += size
            val dest = File(blobs, digest.replace(':', '_'))
            if (dest.exists()) { progress("Layer ${i + 1}/${layers.size} já existe"); return@forEachIndexed }
            var last = 0L
            reg.blob(ref, digest, dest) { got ->
                if (got - last > 2_000_000 || got == size) { last = got; progress("Layer ${i + 1}/${layers.size}: ${mb(got)}/${mb(size)} MB") }
            }
        }
        synchronized(this) {
            val tag = ref.display
            images().filter { it.getString("Id") != configDigest && it.getJSONArray("RepoTags").strings().contains(tag) }.forEach {
                it.put("RepoTags", it.getJSONArray("RepoTags").strings().filter { t -> t != tag }.toJson()); saveImage(it)
            }
            val img = imageFile(configDigest).takeIf { it.exists() }?.let { JSONObject(it.readText()) } ?: JSONObject()
            val tags = (img.optJSONArray("RepoTags").strings() + tag).distinct()
            img.put("Id", configDigest).put("RepoTags", tags.toJson()).put("Config", config).put("Size", total)
                .put("Created", config.optString("created")).put("Pulled", System.currentTimeMillis())
                .put("Layers", JSONArray(layers.map { JSONObject().put("digest", it.getString("digest")).put("size", it.optLong("size")) }))
            saveImage(img)
            progress("Imagem pronta: $tag (${mb(total)} MB comprimida)")
            listener?.invoke()
            return img
        }
    }

    @Synchronized
    fun removeImage(name: String, force: Boolean) {
        val img = findImage(name) ?: throw ApiError(404, "No such image: $name")
        val users = containers().filter { it.getString("ImageId") == img.getString("Id") }
        if (users.isNotEmpty() && !force) throw ApiError(409, "imagem em uso por ${users.joinToString { it.getString("Name") }}")
        imageFile(img.getString("Id")).delete()
        val stillUsed = images().flatMap { it.getJSONArray("Layers").objects().map { l -> l.getString("digest") } }.toSet()
        img.getJSONArray("Layers").objects().map { it.getString("digest") }.filter { it !in stillUsed }
            .forEach { File(blobs, it.replace(':', '_')).delete() }
        listener?.invoke()
    }

    private fun imageFile(id: String) = File(imagesDir, id.removePrefix("sha256:") + ".json")
    private fun saveImage(img: JSONObject) = atomicWrite(imageFile(img.getString("Id")), img.toString())

    // ---------------- containers ----------------

    /** Includes containers still being created (no "State" yet); used for name reservation. */
    private fun rawContainers(): List<JSONObject> = containersDir.listFiles().orEmpty()
        .mapNotNull { d -> File(d, "config.json").takeIf { it.exists() }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() } }

    fun containers(): List<JSONObject> = rawContainers().filter { it.has("State") }.sortedByDescending { it.optLong("Created") }

    fun container(idOrName: String): JSONObject {
        val key = idOrName.removePrefix("/")
        val all = containers()
        return all.firstOrNull { it.getString("Name") == key } ?: all.firstOrNull { it.getString("Id") == key }
            ?: all.filter { it.getString("Id").startsWith(key) }.singleOrNull()
            ?: throw ApiError(404, "No such container: $idOrName")
    }

    fun create(name: String?, body: JSONObject): JSONObject {
        val imageName = body.optString("Image").ifEmpty { throw ApiError(400, "Image é obrigatório") }
        val img = findImage(imageName) ?: throw ApiError(404, "No such image: $imageName")
        val cfg = img.getJSONObject("Config").optJSONObject("config") ?: JSONObject()
        val entrySet = body.has("Entrypoint") && !body.isNull("Entrypoint")
        val entry = if (entrySet) strList(body.get("Entrypoint")) else cfg.optJSONArray("Entrypoint").strings()
        val cmd = when {
            body.has("Cmd") && !body.isNull("Cmd") -> strList(body.get("Cmd"))
            entrySet -> emptyList()
            else -> cfg.optJSONArray("Cmd").strings()
        }
        val argv = entry + cmd
        if (argv.isEmpty()) throw ApiError(400, "nenhum comando: a imagem não define Entrypoint/Cmd")
        val env = LinkedHashMap<String, String>()
        (cfg.optJSONArray("Env").strings() + body.optJSONArray("Env").strings()).forEach { e ->
            val k = e.substringBefore('='); if (e.contains('=')) env[k] = e.substringAfter('=') else System.getenv(k)?.let { env[k] = it }
        }
        val id = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val cname = (name ?: "").removePrefix("/").ifEmpty { "pv_" + id.take(8) }
        if (!Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]*").matches(cname)) throw ApiError(400, "nome inválido: $cname")
        val warnings = ArrayList<String>()
        val host = body.optJSONObject("HostConfig") ?: JSONObject()
        if ((host.optJSONObject("PortBindings")?.length() ?: 0) > 0)
            warnings += "PocketVPS usa a rede do celular: -p é ignorado, o serviço escuta direto na porta dele (use portas >= 1024)"
        val networks = resolveNetworks(host, body.optJSONObject("NetworkingConfig"))
        val dir: File
        synchronized(this) {
            if (rawContainers().any { it.getString("Name") == cname }) throw ApiError(409, "nome em uso: $cname")
            dir = File(containersDir, id); dir.mkdirs()
            atomicWrite(File(dir, "config.json"), JSONObject().put("Id", id).put("Name", cname).toString()) // reserve name
        }
        val hostname = body.optString("Hostname").ifEmpty { id.take(12) }
        val mounts: JSONArray
        try {
            val rootfs = File(dir, "rootfs").toPath()
            img.getJSONArray("Layers").objects().forEach { TarLayer.applyFile(File(blobs, it.getString("digest").replace(':', '_')), rootfs) }
            val etc = rootfs.resolve("etc"); if (!Files.isDirectory(etc, NOFOLLOW_LINKS)) Files.createDirectories(etc)
            listOf("resolv.conf", "hosts", "hostname").forEach { TarLayer.deleteTree(etc.resolve(it)) }
            File(etc.toFile(), "resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
            File(etc.toFile(), "hostname").writeText("$hostname\n")
            mounts = resolveMounts(host, rootfs, warnings)
        } catch (e: Exception) {
            TarLayer.deleteTree(dir.toPath()); throw e
        }
        val c = JSONObject().put("Id", id).put("Name", cname).put("Image", imageName).put("ImageId", img.getString("Id"))
            .put("Created", System.currentTimeMillis() / 1000).put("Path", argv.first()).put("Args", argv.drop(1).toJson())
            .put("Env", env.map { "${it.key}=${it.value}" }.toJson()).put("WorkingDir", body.optString("WorkingDir").ifEmpty { cfg.optString("WorkingDir").ifEmpty { "/" } })
            .put("RestartPolicy", host.optJSONObject("RestartPolicy")?.optString("Name").orEmpty().ifEmpty { "no" })
            .put("ExposedPorts", cfg.optJSONObject("ExposedPorts") ?: JSONObject()).put("RestartCount", 0)
            .put("Tty", body.optBoolean("Tty")).put("OpenStdin", body.optBoolean("OpenStdin")).put("StdinOnce", body.optBoolean("StdinOnce"))
            .put("AutoRemove", host.optBoolean("AutoRemove")).put("Hostname", hostname)
            .put("Healthcheck", body.optJSONObject("Healthcheck") ?: cfg.optJSONObject("Healthcheck") ?: JSONObject.NULL)
            .put("Labels", body.optJSONObject("Labels") ?: JSONObject()).put("Mounts", mounts).put("Networks", networks)
            .put("NetworkMode", host.optString("NetworkMode").ifEmpty { "default" })
            .put("State", JSONObject().put("Status", "created").put("Running", false).put("Pid", 0).put("ExitCode", 0)
                .put("StartedAt", ZERO_TIME).put("FinishedAt", ZERO_TIME))
        save(c)
        refreshHosts()
        Events.container("create", c)
        listener?.invoke()
        return JSONObject().put("Id", id).put("Warnings", JSONArray(warnings))
    }

    /** HostConfig.NetworkMode + NetworkingConfig.EndpointsConfig → {network: {Aliases, NetworkID}}. */
    private fun resolveNetworks(host: JSONObject, netCfg: JSONObject?): JSONObject {
        val out = JSONObject()
        val mode = host.optString("NetworkMode").ifEmpty { "default" }.let { if (it == "default") "bridge" else it }
        val endpoints = netCfg?.optJSONObject("EndpointsConfig") ?: JSONObject()
        val norm = { n: String -> if (n == "default") "bridge" else n }
        val names = (listOf(mode) + endpoints.keys().asSequence().map(norm).toList()).distinct()
        for (n in names) {
            if (n.startsWith("container:")) continue
            val net = Networks.find(n) ?: throw ApiError(404, "network $n not found")
            val aliases = (endpoints.optJSONObject(n) ?: endpoints.optJSONObject("default").takeIf { n == "bridge" })?.optJSONArray("Aliases") ?: JSONArray()
            out.put(net.getString("Name"), JSONObject().put("Aliases", aliases).put("NetworkID", net.getString("Id")))
        }
        return out
    }

    /**
     * -v/Binds and Mounts → [{Type, Name, Source, Destination, RW}]. Named/anonymous volumes live in the app;
     * bind sources that don't exist on the phone (e.g. a PC path sent by compose) map to an app-managed dir.
     */
    private fun resolveMounts(host: JSONObject, rootfs: java.nio.file.Path, warnings: MutableList<String>): JSONArray {
        class Spec(val type: String, val source: String, val target: String, val ro: Boolean, val labels: JSONObject?)
        val specs = ArrayList<Spec>()
        host.optJSONArray("Binds").strings().forEach { b ->
            val parts = b.split(':')
            // Windows sources look like C:\x:/dst — rejoin the drive letter.
            val (src, rest) = if (parts.size >= 3 && parts[0].length == 1) ("${parts[0]}:${parts[1]}" to parts.drop(2)) else (parts[0] to parts.drop(1))
            val dst = rest.firstOrNull() ?: throw ApiError(400, "bind inválido: $b")
            val ro = rest.getOrNull(1)?.split(',')?.contains("ro") == true
            specs += Spec(if (src.startsWith("/") || src.contains('\\') || src.contains(':')) "bind" else "volume", src, dst, ro, null)
        }
        host.optJSONArray("Mounts").objects().forEach { m ->
            val type = m.optString("Type").ifEmpty { "volume" }
            if (type != "bind" && type != "volume") { warnings += "mount do tipo $type ignorado"; return@forEach }
            specs += Spec(type, m.optString("Source"), m.optString("Target"), m.optBoolean("ReadOnly"), m.optJSONObject("VolumeOptions")?.optJSONObject("Labels"))
        }
        val out = JSONArray()
        for (s in specs) {
            if (!s.target.startsWith("/")) throw ApiError(400, "destino do volume precisa ser absoluto: ${s.target}")
            val comps = TarLayer.components(s.target) ?: throw ApiError(400, "destino inválido: ${s.target}")
            val inRoot = TarLayer.resolveInRoot(rootfs, comps)
            val m = JSONObject().put("Type", s.type).put("Destination", s.target).put("RW", !s.ro).put("Mode", if (s.ro) "ro" else "")
            if (s.type == "volume") {
                val existed = s.source.isNotEmpty() && Volumes.get(s.source) != null
                val v = Volumes.create(s.source.ifEmpty { null }, s.labels, anonymous = s.source.isEmpty())
                val data = Volumes.data(v.getString("Name"))
                if (!existed) Volumes.copyUp(inRoot, data.toPath())
                m.put("Name", v.getString("Name")).put("Source", data.path).put("Driver", "local")
                Files.createDirectories(inRoot)
            } else {
                val f = File(s.source)
                val hostPath = if (s.source.startsWith("/") && f.exists()) f else {
                    val safe = s.source.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').takeLast(60)
                    File(File(root, "binds"), "$safe-${Registry.sha256(s.source.toByteArray()).take(8)}").apply { mkdirs() }
                        .also { warnings += "bind ${s.source} não existe no celular: usando pasta do app ${it.path}" }
                }
                if (hostPath.isDirectory) Files.createDirectories(inRoot)
                else { Files.createDirectories(inRoot.parent); if (!Files.exists(inRoot, NOFOLLOW_LINKS)) Files.createFile(inRoot) }
                m.put("Source", hostPath.path).put("Propagation", "rprivate")
            }
            if (s.ro) warnings += "${s.target}: somente-leitura (ro) não é aplicado pelo proot"
            out.put(m)
        }
        return out
    }

    /** "DNS": every container's /etc/hosts maps names/aliases of containers sharing a network to 127.0.0.1. */
    @Synchronized
    fun refreshHosts() {
        val all = containers()
        for (c in all) {
            val nets = c.optJSONObject("Networks")?.keys()?.asSequence()?.toSet().orEmpty()
            val peers = all.filter { o -> o !== c && o.optJSONObject("Networks")?.keys()?.asSequence()?.any { it in nets } == true }
            val sb = StringBuilder("127.0.0.1 localhost ${c.optString("Hostname", c.getString("Id").take(12))} ${c.getString("Name")}")
            c.optJSONObject("Networks")?.let { n -> n.keys().forEach { k -> n.getJSONObject(k).optJSONArray("Aliases").strings().forEach { sb.append(' ').append(it) } } }
            sb.append('\n')
            peers.forEach { p ->
                val names = linkedSetOf(p.getString("Name"), p.getString("Id").take(12))
                p.getJSONObject("Networks").let { n -> n.keys().forEach { k -> if (k in nets) names += n.getJSONObject(k).optJSONArray("Aliases").strings() } }
                sb.append("127.0.0.1 ").append(names.joinToString(" ")).append('\n')
            }
            sb.append("::1 localhost ip6-localhost ip6-loopback\n")
            val etc = File(File(File(containersDir, c.getString("Id")), "rootfs"), "etc")
            runCatching { TarLayer.deleteTree(File(etc, "hosts").toPath()); File(etc, "hosts").writeText(sb.toString()) }
        }
    }

    fun rename(idOrName: String, newName: String) {
        if (!Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]*").matches(newName)) throw ApiError(400, "nome inválido: $newName")
        synchronized(this) {
            if (rawContainers().any { it.getString("Name") == newName }) throw ApiError(409, "nome em uso: $newName")
            val c = container(idOrName); val old = c.getString("Name")
            save(c.put("Name", newName))
            Events.container("rename", c, mapOf("oldName" to "/$old"))
        }
        refreshHosts(); listener?.invoke()
    }

    fun connect(idOrName: String, network: String, aliases: JSONArray?) {
        val net = Networks.find(network) ?: throw ApiError(404, "network $network not found")
        synchronized(this) {
            val c = container(idOrName)
            val nets = c.optJSONObject("Networks") ?: JSONObject()
            nets.put(net.getString("Name"), JSONObject().put("Aliases", aliases ?: JSONArray()).put("NetworkID", net.getString("Id")))
            save(c.put("Networks", nets))
        }
        refreshHosts()
    }

    fun disconnect(idOrName: String, network: String) {
        val net = Networks.find(network) ?: throw ApiError(404, "network $network not found")
        synchronized(this) { val c = container(idOrName); c.optJSONObject("Networks")?.remove(net.getString("Name")); save(c) }
        refreshHosts()
    }

    fun isRunning(id: String) = running.containsKey(id)

    fun start(idOrName: String) {
        val c = container(idOrName)
        val id = c.getString("Id")
        synchronized(this) {
            if (running.containsKey(id)) return
            userStopped.remove(id)
            val dir = File(containersDir, id)
            val log = File(dir, "log")
            if (log.length() > 32L shl 20) log.delete() // shortcut: drops old logs past 32 MB; evolve to rotation
            val argv = listOf(c.getString("Path")) + c.getJSONArray("Args").strings()
            val tty = c.optBoolean("Tty")
            val proc = launch(c, argv, tty, File(dir, "main"))
            val stdin = if (c.optBoolean("OpenStdin")) proc.process.outputStream else null
            // No -i: give the process EOF like docker does. With a TTY, keep it open (EOF would mean ^D).
            if (stdin == null && !tty) runCatching { proc.process.outputStream.close() }
            val run = Running(proc, stdin)
            running[id] = run
            setState(c, running = true, pid = proc.pid)
            startHealth(c, run)
            Thread({ pumpAndWait(id, proc.process, log) }, "pv-wait-$id").apply { isDaemon = true }.start()
        }
        Events.container("start", c)
        listener?.invoke()
    }

    /** Copies the container's output to its log and to attached clients, then handles exit/restart. */
    private fun pumpAndWait(id: String, p: Process, log: File) {
        runCatching {
            FileOutputStream(log, true).use { lf ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = p.inputStream.read(buf); if (n < 0) break
                    lf.write(buf, 0, n)
                    subs[id]?.let { list -> if (list.isNotEmpty()) { val chunk = buf.copyOf(n); list.forEach { it.offer(chunk) } } }
                }
            }
        }
        val code = p.waitFor()
        running.remove(id)
        val c = runCatching { container(id) }.getOrNull()
        if (c != null) setState(c, running = false, exitCode = code)
        if (c != null) Events.container("die", c, mapOf("exitCode" to code.toString()))
        val autoRemove = c?.optBoolean("AutoRemove") == true
        if (autoRemove) runCatching { destroy(c!!, removeVolumes = true) }
        synchronized(exitLock) { exitSeq[id] = (exitSeq[id] ?: 0) + 1; lastExit[id] = code; exitLock.notifyAll() }
        subs[id]?.forEach { it.offer(END) }
        listener?.invoke()
        if (c == null || autoRemove) return
        val policy = c.optString("RestartPolicy")
        val again = id !in userStopped && (policy == "always" || policy == "unless-stopped" || (policy == "on-failure" && code != 0))
        if (again) {
            val n = c.optInt("RestartCount") + 1
            save(c.put("RestartCount", n))
            Thread.sleep(minOf(1000L shl minOf(n, 6), 60_000L))
            if (id !in userStopped) runCatching { start(id) }
        }
    }

    fun stop(idOrName: String, timeoutSec: Int = 10) {
        val id = container(idOrName).getString("Id")
        userStopped.add(id)
        // Like Docker, stopping a container ends every process in it, including `docker exec -d` ones.
        execs.values.filter { it.containerId == id && it.running }.forEach { s -> s.proc?.let { runCatching { terminate(it, 0) } } }
        val r = running[id] ?: return
        Events.container(if (timeoutSec == 0) "kill" else "stop", container(id))
        terminate(r.proc, timeoutSec)
    }

    private fun terminate(proc: Proc, timeoutSec: Int) {
        val pid = proc.pid
        val tree = if (pid > 0) descendants(pid) else emptyList()
        tree.forEach { runCatching { Os.kill(it, OsConstants.SIGTERM) } }
        if (tree.isEmpty() && pid > 0) runCatching { Os.kill(pid, OsConstants.SIGTERM) }
        if (!proc.process.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)) {
            (if (pid > 0) descendants(pid) + pid else emptyList()).forEach { runCatching { Os.kill(it, OsConstants.SIGKILL) } }
            proc.process.destroy()
            proc.process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    // ---------------- healthcheck ----------------

    class Health {
        @Volatile var status = "starting"
        @Volatile var failingStreak = 0
        val log = ArrayDeque<JSONObject>()
        fun toJson() = synchronized(log) { JSONObject().put("Status", status).put("FailingStreak", failingStreak).put("Log", JSONArray(log.toList())) }
    }

    private val health = ConcurrentHashMap<String, Health>()

    fun health(id: String): Health? = health[id]

    /** Probe argv for a Docker healthcheck Test, or null when there is none (or NONE). */
    fun healthArgv(test: List<String>): List<String>? = when (test.firstOrNull()) {
        "CMD" -> test.drop(1).ifEmpty { null }
        "CMD-SHELL" -> listOf("/bin/sh", "-c", test.drop(1).joinToString(" "))
        else -> null
    }

    /**
     * Runs the probe every Interval while this run is alive. Failures inside StartPeriod don't count; Retries
     * consecutive failures make it unhealthy. Durations come in nanoseconds (Docker API); 0 means the default.
     */
    private fun startHealth(c: JSONObject, run: Running) {
        val hc = c.optJSONObject("Healthcheck") ?: return
        val argv = healthArgv(hc.optJSONArray("Test").strings()) ?: return
        val id = c.getString("Id")
        fun dur(key: String, def: Long) = hc.optLong(key).takeIf { it > 0 }?.div(1_000_000) ?: def
        val interval = dur("Interval", 30_000); val timeout = dur("Timeout", 30_000); val startPeriod = dur("StartPeriod", 0)
        val retries = hc.optInt("Retries").takeIf { it > 0 } ?: 3
        val h = Health(); health[id] = h
        val began = System.currentTimeMillis()
        Thread({
            while (running[id] === run) {
                Thread.sleep(interval)
                if (running[id] !== run) break
                val start = now()
                val (code, output) = runCatching { exec(id, argv, (timeout + 999) / 1000) }.getOrElse { -1 to (it.message ?: "erro") }
                if (running[id] !== run) break
                val entry = JSONObject().put("Start", start).put("End", now()).put("ExitCode", code).put("Output", output.takeLast(4096))
                synchronized(h.log) { h.log.addLast(entry); while (h.log.size > 5) h.log.removeFirst() }
                val before = h.status
                if (code == 0) { h.failingStreak = 0; h.status = "healthy" }
                else if (h.status != "starting" || System.currentTimeMillis() - began >= startPeriod) {
                    h.failingStreak++
                    if (h.failingStreak >= retries) h.status = "unhealthy"
                }
                if (h.status != before) { runCatching { Events.container("health_status: ${h.status}", container(id)) }; listener?.invoke() }
                // Opt-in autoheal (Docker itself never restarts unhealthy containers): end the run so the
                // restart policy brings it back. For processes that hang instead of exiting, e.g. cloudflared.
                if (h.status == "unhealthy" && c.optJSONObject("Labels")?.optString("pocketvps.autoheal") == "true") {
                    runCatching { Events.container("kill", container(id)) }
                    terminate(run.proc, 10)
                    break
                }
            }
        }, "pv-health-$id").apply { isDaemon = true }.start()
    }

    // ---------------- attach / wait / exec ----------------

    /** Output chunks of a container's next run; [END] marks its exit. Register before start() for docker run -it. */
    fun subscribe(id: String): LinkedBlockingQueue<ByteArray> =
        LinkedBlockingQueue<ByteArray>().also { subs.computeIfAbsent(id) { CopyOnWriteArrayList() }.add(it) }

    fun unsubscribe(id: String, q: LinkedBlockingQueue<ByteArray>) { subs[id]?.remove(q) }

    fun stdinOf(id: String): OutputStream? = running[id]?.stdin

    fun resize(id: String, cols: Int, rows: Int) { running[id]?.proc?.resize(cols, rows) }

    fun exitSeq(id: String) = synchronized(exitLock) { exitSeq[id] ?: 0 }

    /** Blocks until the container exits after [afterSeq] (see [exitSeq]); returns its exit code. */
    fun awaitExit(id: String, afterSeq: Int): Int = synchronized(exitLock) {
        while ((exitSeq[id] ?: 0) <= afterSeq) exitLock.wait()
        lastExit[id] ?: 0
    }

    class ExecSession(val id: String, val containerId: String, val argv: List<String>, val tty: Boolean, val attachStdin: Boolean,
                      val env: List<String>, val workdir: String?) {
        @Volatile var proc: Proc? = null
        @Volatile var exitCode: Int? = null
        val running get() = proc != null && exitCode == null
    }

    private val execs = ConcurrentHashMap<String, ExecSession>()

    fun execCreate(idOrName: String, body: JSONObject): String {
        val c = container(idOrName)
        val argv = body.optJSONArray("Cmd").strings().ifEmpty { throw ApiError(400, "Cmd é obrigatório") }
        val id = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        execs[id] = ExecSession(id, c.getString("Id"), argv, body.optBoolean("Tty"), body.optBoolean("AttachStdin"),
            body.optJSONArray("Env").strings(), body.optString("WorkingDir").ifEmpty { null })
        return id
    }

    fun execSession(id: String) = execs[id] ?: throw ApiError(404, "No such exec instance: $id")

    fun execStart(s: ExecSession, cols: Int = 80, rows: Int = 24): Proc {
        if (s.proc != null) throw ApiError(409, "exec já iniciado")
        val c = container(s.containerId)
        val proc = launch(c, s.argv, s.tty, File(File(root, "tmp"), "exec-${s.id.take(16)}"), s.env, s.workdir, cols, rows)
        if (!s.attachStdin && !s.tty) runCatching { proc.process.outputStream.close() }
        s.proc = proc
        return proc
    }

    fun execFinished(s: ExecSession, code: Int) {
        s.exitCode = code
        // shortcut: finished sessions are kept for `docker exec` to read the exit code; pruned after 50 entries.
        if (execs.size > 50) execs.values.filter { it.exitCode != null && it !== s }.take(execs.size - 50).forEach { execs.remove(it.id) }
    }

    fun kill(idOrName: String) = stop(idOrName, 0)

    fun remove(idOrName: String, force: Boolean, removeVolumes: Boolean = false) {
        val c = container(idOrName)
        val id = c.getString("Id")
        if (running.containsKey(id)) {
            if (!force) throw ApiError(409, "container ${c.getString("Name")} está rodando; pare antes ou use -f")
            // pumpAndWait may AutoRemove it; with a non-auto container we delete it ourselves.
            stop(id, 0)
            if (c.optBoolean("AutoRemove")) return
        }
        destroy(c, removeVolumes)
    }

    private fun destroy(c: JSONObject, removeVolumes: Boolean) {
        val cid = c.getString("Id")
        execs.values.filter { it.containerId == cid && it.running }.forEach { s -> s.proc?.let { runCatching { terminate(it, 0) } } }
        execs.values.removeAll { it.containerId == cid }
        TarLayer.deleteTree(File(containersDir, c.getString("Id")).toPath())
        Events.container("destroy", c)
        if (removeVolumes) c.optJSONArray("Mounts").objects().filter { it.optString("Type") == "volume" }.forEach { m ->
            val v = Volumes.get(m.optString("Name")) ?: return@forEach
            if (v.optBoolean("Anonymous") && Volumes.usedBy(v.getString("Name")).isEmpty()) runCatching { Volumes.remove(v.getString("Name"), false) }
        }
        refreshHosts()
        listener?.invoke()
    }

    /** Host path for [path] inside the container (rootfs or one of its volume/bind mounts). */
    fun containerPath(c: JSONObject, path: String): java.nio.file.Path =
        Archive.hostPath(c.optJSONArray("Mounts").objects(), File(File(containersDir, c.getString("Id")), "rootfs").toPath(), path)

    fun logFile(idOrName: String) = File(File(containersDir, container(idOrName).getString("Id")), "log")

    /** Runs a one-off command inside the container's rootfs (works whether or not it is running). */
    fun exec(idOrName: String, argv: List<String>, timeoutSec: Long = 300): Pair<Int, String> {
        val c = container(idOrName)
        val pb = ProcessBuilder(prootArgs(c, argv, null)).redirectErrorStream(true)
        prootEnv(pb.environment(), c)
        val p = pb.start()
        p.outputStream.close()
        val out = StringBuilder()
        val reader = Thread { p.inputStream.bufferedReader().forEachLine { synchronized(out) { if (out.length < 200_000) out.append(it).append('\n') } } }.apply { start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroy(); synchronized(out) { out.append("[tempo esgotado]\n") } }
        reader.join(2000)
        return (if (p.isAlive) -1 else p.exitValue()) to synchronized(out) { out.toString() }
    }

    fun autostart() = containers().filter { it.optString("RestartPolicy") in listOf("always", "unless-stopped") && !isRunning(it.getString("Id")) }
        .forEach { runCatching { start(it.getString("Id")) } }

    fun stopAll() = running.keys.toList().forEach { runCatching { stop(it, 5) } }

    // ---------------- proot ----------------

    private val libDir get() = File(app.applicationInfo.nativeLibraryDir)

    class Proc(val process: Process, val pid: Int, private val ctl: File?) {
        /** Only for TTY processes: pvpty re-reads <ctl>.size on SIGUSR1. */
        fun resize(cols: Int, rows: Int) {
            val c = ctl ?: return
            if (cols <= 0 || rows <= 0) return
            File(c.path + ".size").writeText("$cols $rows")
            if (pid > 0) runCatching { Os.kill(pid, OsConstants.SIGUSR1) }
        }
    }

    /** Starts proot for [argv]; with [tty] it runs under the pvpty helper so the guest gets a real terminal. */
    private fun launch(c: JSONObject, argv: List<String>, tty: Boolean, ctl: File, extraEnv: List<String> = emptyList(),
                       workdir: String? = null, cols: Int = 80, rows: Int = 24): Proc {
        val pidFile = File(ctl.path + ".pid").apply { delete() }
        val proot = prootArgs(c, argv, workdir)
        val cmd = if (tty) listOf(File(libDir, "libpvpty.so").path, ctl.path, "$cols", "$rows") + proot
        else listOf("/system/bin/sh", "-c", "echo \$\$ > \"\$0\"; exec \"\$@\"", pidFile.path) + proot
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        prootEnv(pb.environment(), c)
        extraEnv.filter { it.contains('=') }.forEach { pb.environment()[it.substringBefore('=')] = it.substringAfter('=') }
        val p = pb.start()
        var pid = 0
        repeat(100) { if (pid == 0) { pid = pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 0; if (pid == 0 && p.isAlive) Thread.sleep(20) } }
        return Proc(p, pid, if (tty) ctl else null)
    }

    private fun prootArgs(c: JSONObject, argv: List<String>, workdir: String?): List<String> {
        val rootfs = File(File(containersDir, c.getString("Id")), "rootfs")
        val env = c.getJSONArray("Env").strings().associate { it.substringBefore('=') to it.substringAfter('=') }
        val exe = resolveExecutable(rootfs, argv.first(), env["PATH"] ?: DEFAULT_PATH)
        return listOf(
            File(libDir, "libproot.so").path, "--kill-on-exit", "-0", "-l",
            "-r", rootfs.path, "-b", "/dev", "-b", "/proc", "-b", "/sys", "-b", "${rootfs.path}/tmp:/dev/shm",
            "-w", (workdir ?: c.optString("WorkingDir", "/")).ifEmpty { "/" },
        ) + c.optJSONArray("Mounts").objects().flatMap { listOf("-b", "${it.getString("Source")}:${it.getString("Destination")}") } +
            exe + argv.drop(1)
    }

    private fun prootEnv(env: MutableMap<String, String>, c: JSONObject) {
        env.clear()
        env["PROOT_TMP_DIR"] = File(root, "tmp").path
        env["PROOT_LOADER"] = File(libDir, "libproot-loader.so").path
        File(libDir, "libproot-loader32.so").takeIf { it.exists() }?.let { env["PROOT_LOADER_32"] = it.path }
        env["PATH"] = DEFAULT_PATH; env["HOME"] = "/root"; env["TERM"] = "xterm"
        env["HOSTNAME"] = c.getString("Id").take(12)
        c.getJSONArray("Env").strings().forEach { env[it.substringBefore('=')] = it.substringAfter('=') }
    }

    /** Looks up a bare command name in the guest PATH (checks the link entry itself, not its host-side target). */
    private fun resolveExecutable(rootfs: File, cmd: String, path: String): String {
        if (cmd.contains('/')) return cmd
        for (dir in path.split(':').filter { it.startsWith("/") }) {
            val p = File(rootfs, dir.trimStart('/') + "/" + cmd).toPath()
            if (Files.exists(p, NOFOLLOW_LINKS)) return "$dir/$cmd".replace("//", "/")
        }
        throw ApiError(400, "executável não encontrado no PATH do container: $cmd")
    }

    /** All descendant pids of [pid], read from /proc (only our own uid's processes are visible). */
    private fun descendants(pid: Int): List<Int> {
        val parent = HashMap<Int, Int>()
        File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().forEach { f ->
            val stat = runCatching { File(f, "stat").readText() }.getOrNull() ?: return@forEach
            val ppid = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull() ?: return@forEach
            parent[f.name.toInt()] = ppid
        }
        val out = ArrayList<Int>(); val queue = ArrayDeque(listOf(pid))
        while (queue.isNotEmpty()) { val p = queue.removeFirst(); parent.filter { it.value == p }.keys.forEach { out += it; queue += it } }
        return out
    }

    // ---------------- persistence ----------------

    @Synchronized
    private fun setState(c: JSONObject, running: Boolean, pid: Int = 0, exitCode: Int = 0) {
        val fresh = runCatching { JSONObject(File(File(containersDir, c.getString("Id")), "config.json").readText()) }.getOrNull() ?: return
        val s = fresh.getJSONObject("State")
        s.put("Running", running).put("Status", if (running) "running" else "exited").put("Pid", if (running) pid else 0)
        if (running) s.put("StartedAt", now()) else s.put("ExitCode", exitCode).put("FinishedAt", now())
        save(fresh)
        c.put("State", s)
    }

    private fun save(c: JSONObject) {
        val dir = File(containersDir, c.getString("Id"))
        if (dir.exists()) atomicWrite(File(dir, "config.json"), c.toString())
    }

    private fun atomicWrite(f: File, text: String) {
        val tmp = File(f.path + ".tmp"); tmp.writeText(text)
        if (!tmp.renameTo(f)) throw IOException("falha ao gravar ${f.name}")
    }

    private fun strList(v: Any): List<String> = when (v) { is JSONArray -> v.strings(); is String -> listOf(v); else -> emptyList() }
    private fun mb(b: Long) = "%.1f".format(Locale.US, b / 1e6)

    const val DEFAULT_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    const val ZERO_TIME = "0001-01-01T00:00:00Z"
    fun now(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
}
