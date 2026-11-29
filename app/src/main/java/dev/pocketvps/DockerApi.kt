package dev.pocketvps

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Subset of the Docker Engine API (v1.41) over plain HTTP, enough for:
 * docker version/info/ps/images/pull/run -d/start/stop/restart/kill/rm/rmi/logs [-f]/inspect.
 * Every request must carry header X-PocketVPS-Token (set it in ~/.docker/config.json "HttpHeaders").
 */
class DockerApi(private val port: Int, private val lan: Boolean, private val token: String) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        val bind = InetAddress.getByName(if (lan) "0.0.0.0" else "127.0.0.1") // adb forward targets IPv4 loopback
        val s = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(bind, port)) }
        server = s
        Thread({
            while (!s.isClosed) {
                val sock = runCatching { s.accept() }.getOrNull() ?: break
                pool.execute { runCatching { sock.use { handle(it) } } }
            }
        }, "pv-api").apply { isDaemon = true }.start()
    }

    fun stop() { runCatching { server?.close() }; pool.shutdownNow() }

    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>,
                      val body: ByteArray, val input: InputStream, val bodyStream: InputStream) {
        fun json() = JSONObject(String(body, Charsets.UTF_8).ifBlank { "{}" })
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 0
        val input = BufferedInputStream(sock.getInputStream())
        val out = sock.getOutputStream()
        val req = readRequest(input) ?: return
        val given = req.headers["x-pocketvps-token"].orEmpty()
        if (!MessageDigest.isEqual(given.toByteArray(), token.toByteArray()))
            return json(out, 401, JSONObject().put("message", "PocketVPS: token ausente ou inválido (header X-PocketVPS-Token)"))
        try {
            route(req, out)
        } catch (e: ApiError) {
            json(out, e.status, JSONObject().put("message", e.message))
        } catch (e: Exception) {
            json(out, 500, JSONObject().put("message", e.message ?: e.toString()))
        }
    }

    private fun route(r: Req, out: OutputStream) {
        val p = r.path.replace(Regex("^/v[0-9.]+"), "")
        val seg = p.trim('/').split('/')
        val m = r.method
        when {
            p == "/_ping" -> text(out, 200, if (m == "HEAD") "" else "OK")
            p == "/version" -> json(out, 200, version())
            p == "/info" -> json(out, 200, info())
            m == "GET" && p == "/images/json" -> json(out, 200, JSONArray(Engine.images().map(::imageSummary)))
            m == "POST" && p == "/images/create" -> pull(r, out)
            seg[0] == "images" && seg.size >= 2 -> {
                val name = seg.drop(1).joinToString("/").removeSuffix("/json")
                if (m == "DELETE") { Engine.removeImage(name, r.query["force"].truthy()); json(out, 200, JSONArray().put(JSONObject().put("Deleted", name))) }
                else json(out, 200, imageInspect(Engine.findImage(name) ?: throw ApiError(404, "No such image: $name")))
            }
            m == "GET" && p == "/containers/json" -> {
                val all = r.query["all"].truthy()
                val f = parseFilters(r.query["filters"])
                json(out, 200, JSONArray(Engine.containers().filter { (all || Engine.isRunning(it.getString("Id"))) && containerMatches(it, f) }.map(::containerSummary)))
            }
            m == "GET" && p == "/events" -> events(r, out)
            m == "GET" && p == "/volumes" -> {
                val f = parseFilters(r.query["filters"])
                val vs = Volumes.list().filter { v -> labelsMatch(v.optJSONObject("Labels"), f["label"].orEmpty()) && (f["name"]?.any { v.getString("Name").contains(it) } ?: true) &&
                    (f["dangling"]?.let { d -> (Volumes.usedBy(v.getString("Name")).isEmpty()) == d.first().truthy() } ?: true) }
                json(out, 200, JSONObject().put("Volumes", JSONArray(vs.map(Volumes::summary))).put("Warnings", JSONArray()))
            }
            m == "POST" && p == "/volumes/create" -> r.json().let { b -> json(out, 201, Volumes.summary(Volumes.create(b.optString("Name").ifEmpty { null }, b.optJSONObject("Labels")))) }
            seg[0] == "volumes" && seg.size == 2 -> when (m) {
                "DELETE" -> { Volumes.remove(seg[1], r.query["force"].truthy()); empty(out, 204) }
                else -> json(out, 200, Volumes.summary(Volumes.get(seg[1]) ?: throw ApiError(404, "get ${seg[1]}: no such volume")))
            }
            m == "GET" && p == "/networks" -> {
                val f = parseFilters(r.query["filters"])
                json(out, 200, JSONArray(Networks.list().filter { n ->
                    labelsMatch(n.optJSONObject("Labels"), f["label"].orEmpty()) && (f["name"]?.any { n.getString("Name") == it || n.getString("Name").contains(it) } ?: true) &&
                        (f["id"]?.any { n.getString("Id").startsWith(it) } ?: true) && (f["driver"]?.contains(n.getString("Driver")) ?: true)
                }.map(Networks::inspect)))
            }
            m == "POST" && p == "/networks/create" -> json(out, 201, Networks.create(r.json()).let { JSONObject().put("Id", it.getString("Id")).put("Warning", "") })
            seg[0] == "networks" && seg.size >= 2 -> {
                when (m to seg.getOrNull(2)) {
                    "DELETE" to null -> { Networks.remove(seg[1]); empty(out, 204) }
                    "POST" to "connect" -> r.json().let { b ->
                        Engine.connect(b.getString("Container"), seg[1], b.optJSONObject("EndpointConfig")?.optJSONArray("Aliases")); empty(out, 200)
                    }
                    "POST" to "disconnect" -> { Engine.disconnect(r.json().getString("Container"), seg[1]); empty(out, 200) }
                    else -> json(out, 200, Networks.inspect(Networks.find(seg[1]) ?: throw ApiError(404, "network ${seg[1]} not found")))
                }
            }
            m == "POST" && p == "/containers/create" -> json(out, 201, Engine.create(r.query["name"], r.json()))
            seg[0] == "containers" && seg.size >= 2 -> container(r, seg[1], seg.getOrNull(2), out)
            seg[0] == "exec" && seg.size >= 3 -> exec(r, seg[1], seg[2], out)
            else -> throw ApiError(404, "PocketVPS ainda não implementa ${r.method} $p")
        }
    }

    private fun container(r: Req, id: String, action: String?, out: OutputStream) {
        when (r.method to action) {
            "GET" to "json" -> json(out, 200, containerInspect(Engine.container(id)))
            "POST" to "start" -> { if (Engine.isRunning(Engine.container(id).getString("Id"))) empty(out, 304) else { Engine.start(id); empty(out, 204) } }
            "POST" to "stop" -> { Engine.stop(id, r.query["t"]?.toIntOrNull() ?: 10); empty(out, 204) }
            "POST" to "kill" -> { Engine.kill(id); empty(out, 204) }
            "POST" to "restart" -> { Engine.stop(id, r.query["t"]?.toIntOrNull() ?: 10); Engine.start(id); empty(out, 204) }
            "POST" to "wait" -> {
                val c = Engine.container(id); val cid = c.getString("Id")
                val seq = Engine.exitSeq(cid)
                val cond = r.query["condition"] ?: "not-running"
                // Headers go out now: the CLI only starts the container after the wait is registered.
                head(out, 200, "application/json", null)
                val code = if (cond == "not-running" && !Engine.isRunning(cid)) c.getJSONObject("State").optInt("ExitCode") else Engine.awaitExit(cid, seq)
                out.write(JSONObject().put("StatusCode", code).toString().toByteArray()); out.flush()
            }
            "DELETE" to null -> { Engine.remove(id, r.query["force"].truthy(), r.query["v"].truthy()); empty(out, 204) }
            "HEAD" to "archive", "GET" to "archive" -> {
                val c = Engine.container(id)
                val path = r.query["path"] ?: throw ApiError(400, "path é obrigatório")
                val host = Engine.containerPath(c, path)
                val stat = Archive.statHeader(host, path)
                if (r.method == "HEAD") return head(out, 200, "application/json", 0, mapOf("X-Docker-Container-Path-Stat" to stat))
                head(out, 200, "application/x-tar", null, mapOf("X-Docker-Container-Path-Stat" to stat))
                // "/dir/." means "the contents of dir" (docker cp c:/dir/. dst)
                val name = if (path.trimEnd('/').endsWith("/.") || path == ".") "." else path.trimEnd('/').substringAfterLast('/').ifEmpty { "." }
                Archive.write(out, host, name)
            }
            "PUT" to "archive" -> {
                val c = Engine.container(id)
                val path = r.query["path"] ?: throw ApiError(400, "path é obrigatório")
                val dest = Engine.containerPath(c, path)
                if (!java.nio.file.Files.exists(dest)) throw ApiError(404, "Could not find the file $path in container ${c.getString("Name")}")
                if (!java.nio.file.Files.isDirectory(dest)) throw ApiError(400, "extraction point is not a directory: $path")
                TarLayer.apply(r.bodyStream, dest)
                val b = ByteArray(8192); while (r.bodyStream.read(b) >= 0) Unit // drain trailing padding/chunk trailer
                empty(out, 200)
            }
            "POST" to "rename" -> { Engine.rename(id, r.query["name"] ?: throw ApiError(400, "name é obrigatório")); empty(out, 204) }
            "GET" to "logs" -> logs(id, r, out)
            "POST" to "attach" -> attach(r, id, out)
            "POST" to "resize" -> { Engine.resize(Engine.container(id).getString("Id"), r.query["w"]?.toIntOrNull() ?: 0, r.query["h"]?.toIntOrNull() ?: 0); empty(out, 200) }
            "POST" to "exec" -> json(out, 201, JSONObject().put("Id", Engine.execCreate(id, r.json())))
            else -> throw ApiError(404, "PocketVPS ainda não implementa ${r.method} /containers/$id/$action")
        }
    }

    /** docker run -it / docker attach: hijacked connection; output fan-out from the container's pump. */
    private fun attach(r: Req, id: String, out: OutputStream) {
        val c = Engine.container(id); val cid = c.getString("Id"); val tty = c.optBoolean("Tty")
        val q = Engine.subscribe(cid)
        try {
            upgrade(r, out)
            if (r.query["logs"].truthy()) Engine.logFile(cid).takeIf { it.exists() }?.readBytes()?.let { b ->
                if (b.isNotEmpty()) { out.write(if (tty) b else dockerFrame(1, b, 0, b.size)); out.flush() }
            }
            if (r.query["stdin"].truthy()) daemon("pv-stdin") { pumpStdin(r.input, { Engine.stdinOf(cid) }, c.optBoolean("StdinOnce")) }
            val wantOut = r.query["stdout"].truthy() || r.query["stderr"].truthy()
            while (true) {
                val chunk = q.take()
                if (chunk === Engine.END) break
                if (wantOut) { out.write(if (tty) chunk else dockerFrame(1, chunk, 0, chunk.size)); out.flush() }
            }
        } finally { Engine.unsubscribe(cid, q) }
    }

    private fun exec(r: Req, execId: String, action: String, out: OutputStream) {
        val s = Engine.execSession(execId)
        when (r.method to action) {
            "GET" to "json" -> json(out, 200, JSONObject().put("ID", s.id).put("ContainerID", s.containerId).put("Running", s.running)
                .put("ExitCode", s.exitCode ?: JSONObject.NULL).put("Pid", s.proc?.pid ?: 0).put("OpenStdin", s.attachStdin)
                .put("OpenStdout", true).put("OpenStderr", true).put("CanRemove", false)
                .put("ProcessConfig", JSONObject().put("tty", s.tty).put("entrypoint", s.argv.first()).put("arguments", s.argv.drop(1).toJson())))
            "POST" to "resize" -> { s.proc?.resize(r.query["w"]?.toIntOrNull() ?: 0, r.query["h"]?.toIntOrNull() ?: 0); empty(out, 200) }
            "POST" to "start" -> {
                val body = r.json()
                val size = body.optJSONArray("ConsoleSize")
                val rows = size?.optInt(0) ?: 24; val cols = size?.optInt(1) ?: 80
                if (body.optBoolean("Detach")) {
                    val proc = Engine.execStart(s, cols, rows)
                    daemon("pv-exec") { runCatching { proc.process.inputStream.use { val b = ByteArray(8192); while (it.read(b) >= 0) Unit } }; Engine.execFinished(s, proc.process.waitFor()) }
                    return empty(out, 200)
                }
                upgrade(r, out)
                val proc = Engine.execStart(s, cols, rows)
                if (s.attachStdin) daemon("pv-exec-stdin") { pumpStdin(r.input, { proc.process.outputStream }, true) }
                runCatching {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = proc.process.inputStream.read(buf); if (n < 0) break
                        out.write(if (s.tty) buf.copyOf(n) else dockerFrame(1, buf, 0, n)); out.flush()
                    }
                }
                // Exit code is recorded before the socket closes: the CLI inspects the exec right after the stream ends.
                Engine.execFinished(s, proc.process.waitFor())
            }
            else -> throw ApiError(404, "PocketVPS ainda não implementa ${r.method} /exec/$execId/$action")
        }
    }

    private fun events(r: Req, out: OutputStream) {
        val f = parseFilters(r.query["filters"])
        val until = r.query["until"]?.toDoubleOrNull()?.toLong()
        val q = Events.subscribe()
        try {
            head(out, 200, "application/json", null)
            var idle = 0
            while (true) {
                if (until != null && System.currentTimeMillis() / 1000 >= until) break
                val e = q.poll(1, java.util.concurrent.TimeUnit.SECONDS)
                if (e == null) {
                    // A bare newline is valid between JSON values; writing it is how a vanished client gets noticed.
                    if (++idle >= 15) { idle = 0; out.write('\n'.code); out.flush() }
                    continue
                }
                if (Events.matches(e, f)) { out.write((e.toString() + "\n").toByteArray()); out.flush() }
            }
        } finally { Events.unsubscribe(q) }
    }

    private fun containerMatches(c: JSONObject, f: Map<String, List<String>>): Boolean {
        val id = c.getString("Id"); val running = Engine.isRunning(id)
        f["label"]?.let { if (!labelsMatch(c.optJSONObject("Labels"), it)) return false }
        f["name"]?.let { v -> if (v.none { c.getString("Name").contains(it.removePrefix("/")) }) return false }
        f["id"]?.let { v -> if (v.none { id.startsWith(it) }) return false }
        f["status"]?.let { v -> if ((if (running) "running" else c.getJSONObject("State").optString("Status")) !in v) return false }
        f["network"]?.let { v -> if (v.none { c.optJSONObject("Networks")?.has(it) == true }) return false }
        f["volume"]?.let { v -> if (v.none { n -> c.optJSONArray("Mounts").objects().any { it.optString("Name") == n || it.optString("Destination") == n } }) return false }
        return true
    }

    private fun networkSettings(c: JSONObject): JSONObject {
        val nets = JSONObject()
        c.optJSONObject("Networks")?.let { n -> n.keys().forEach { k -> val e = n.getJSONObject(k)
            nets.put(k, JSONObject().put("NetworkID", e.optString("NetworkID")).put("EndpointID", Registry.sha256((c.getString("Id") + k).toByteArray()))
                .put("Aliases", e.optJSONArray("Aliases") ?: JSONArray()).put("IPAddress", "127.0.0.1").put("IPPrefixLen", 8).put("Gateway", "").put("MacAddress", ""))
        } }
        return JSONObject().put("Networks", nets).put("Ports", JSONObject()).put("IPAddress", "").put("Gateway", "")
    }

    private fun mounts(c: JSONObject) = JSONArray(c.optJSONArray("Mounts").objects().map { JSONObject(it.toString()).put("Propagation", it.optString("Propagation")) })

    /** Copies client stdin into the process, waiting for it to exist (docker run attaches before starting). */
    private fun pumpStdin(input: InputStream, target: () -> OutputStream?, closeOnEof: Boolean) {
        var t = target(); var waited = 0
        while (t == null && waited < 60_000) { Thread.sleep(50); waited += 50; t = target() }
        t ?: return
        val buf = ByteArray(4096)
        runCatching { while (true) { val n = input.read(buf); if (n < 0) break; t.write(buf, 0, n); t.flush() } }
        if (closeOnEof) runCatching { t.close() }
    }

    private fun upgrade(r: Req, out: OutputStream) {
        if (r.headers["upgrade"].isNullOrEmpty()) return head(out, 200, "application/vnd.docker.raw-stream", null)
        out.write(("HTTP/1.1 101 UPGRADED\r\nContent-Type: application/vnd.docker.raw-stream\r\nConnection: Upgrade\r\n" +
            "Upgrade: tcp\r\nApi-Version: $API_VERSION\r\n\r\n").toByteArray())
        out.flush()
    }

    private fun daemon(name: String, f: () -> Unit) = Thread(f, name).apply { isDaemon = true }.start()

    private fun pull(r: Req, out: OutputStream) {
        val from = r.query["fromImage"] ?: throw ApiError(400, "fromImage é obrigatório")
        val tag = r.query["tag"].orEmpty()
        val name = when { tag.isEmpty() -> from; tag.startsWith("sha256:") -> "$from@$tag"; else -> "$from:$tag" }
        head(out, 200, "application/json", null)
        try {
            Engine.pull(name) { msg -> out.write((JSONObject().put("status", msg).toString() + "\n").toByteArray()); out.flush() }
            out.write((JSONObject().put("status", "Status: Downloaded newer image for ${ImageRef.parse(name).display}").toString() + "\n").toByteArray())
        } catch (e: Exception) {
            val msg = e.message ?: e.toString()
            out.write((JSONObject().put("errorDetail", JSONObject().put("message", msg)).put("error", msg).toString() + "\n").toByteArray())
        }
        out.flush()
    }

    private fun logs(id: String, r: Req, out: OutputStream) {
        val c = Engine.container(id); val cid = c.getString("Id")
        val tty = c.optBoolean("Tty") // TTY containers log raw bytes; the CLI only demuxes when Tty=false
        val file = Engine.logFile(cid)
        val follow = r.query["follow"].truthy()
        head(out, 200, "application/vnd.docker.raw-stream", null)
        var pos = 0L
        r.query["tail"]?.toIntOrNull()?.let { n -> pos = tailOffset(file, n) }
        val buf = ByteArray(32 * 1024)
        while (true) {
            if (file.exists() && file.length() > pos) {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(pos)
                    while (true) { val n = raf.read(buf); if (n <= 0) break; out.write(if (tty) buf.copyOf(n) else dockerFrame(1, buf, 0, n)); pos += n }
                }
                out.flush()
            }
            if (!follow || !Engine.isRunning(cid)) break
            Thread.sleep(250)
        }
    }

    private fun tailOffset(f: java.io.File, lines: Int): Long {
        if (!f.exists() || lines < 0) return 0
        RandomAccessFile(f, "r").use { raf ->
            var pos = raf.length(); var seen = 0
            while (pos > 0) { pos--; raf.seek(pos); if (raf.read() == '\n'.code && pos != raf.length() - 1 && ++seen == lines) return pos + 1 }
        }
        return 0
    }

    // ---------------- JSON shapes ----------------

    private fun version() = JSONObject().put("Version", "24.0.0-pocketvps").put("ApiVersion", API_VERSION).put("MinAPIVersion", "1.24")
        .put("Os", "linux").put("Arch", Engine.arch).put("KernelVersion", System.getProperty("os.version")).put("GoVersion", "n/a")
        .put("GitCommit", "pocketvps").put("BuildTime", "").put("Platform", JSONObject().put("Name", "PocketVPS (proot, sem KVM)"))

    private fun info(): JSONObject {
        val cs = Engine.containers()
        val run = cs.count { Engine.isRunning(it.getString("Id")) }
        return JSONObject().put("ID", "pocketvps").put("Name", android.os.Build.MODEL).put("Containers", cs.size).put("ContainersRunning", run)
            .put("ContainersStopped", cs.size - run).put("ContainersPaused", 0).put("Images", Engine.images().size)
            .put("Driver", "proot-copy").put("OperatingSystem", "Android ${android.os.Build.VERSION.RELEASE} (PocketVPS)").put("OSType", "linux")
            .put("Architecture", Engine.arch).put("NCPU", Runtime.getRuntime().availableProcessors()).put("MemTotal", 0)
            .put("KernelVersion", System.getProperty("os.version")).put("ServerVersion", "24.0.0-pocketvps").put("DockerRootDir", Engine.root.path)
            .put("SystemTime", Engine.now()).put("SecurityOptions", JSONArray()).put("Warnings", JSONArray().put("sem cgroups/namespaces: sem limites de CPU/memória e sem isolamento de rede"))
    }

    private fun imageSummary(i: JSONObject) = JSONObject().put("Id", i.getString("Id")).put("ParentId", "")
        .put("RepoTags", i.getJSONArray("RepoTags")).put("RepoDigests", JSONArray()).put("Created", epoch(i.optString("Created")))
        .put("Size", i.optLong("Size")).put("SharedSize", -1).put("VirtualSize", i.optLong("Size")).put("Labels", JSONObject()).put("Containers", -1)

    private fun imageInspect(i: JSONObject) = JSONObject().put("Id", i.getString("Id")).put("RepoTags", i.getJSONArray("RepoTags"))
        .put("Created", i.optString("Created")).put("Size", i.optLong("Size")).put("Os", "linux").put("Architecture", Engine.arch)
        .put("Config", i.getJSONObject("Config").optJSONObject("config") ?: JSONObject()).put("RootFS", JSONObject().put("Type", "layers"))

    private fun containerSummary(c: JSONObject): JSONObject {
        val s = c.getJSONObject("State")
        return JSONObject().put("Id", c.getString("Id")).put("Names", JSONArray().put("/" + c.getString("Name")))
            .put("Image", c.getString("Image")).put("ImageID", c.getString("ImageId"))
            .put("Command", (listOf(c.getString("Path")) + c.getJSONArray("Args").strings()).joinToString(" "))
            .put("Created", c.optLong("Created")).put("Ports", JSONArray()).put("Labels", c.optJSONObject("Labels") ?: JSONObject())
            .put("State", if (Engine.isRunning(c.getString("Id"))) "running" else s.optString("Status"))
            .put("Status", statusText(c)).put("HostConfig", JSONObject().put("NetworkMode", c.optString("NetworkMode", "default")))
            .put("Mounts", mounts(c)).put("NetworkSettings", JSONObject().put("Networks", networkSettings(c).getJSONObject("Networks")))
    }

    private fun containerInspect(c: JSONObject): JSONObject {
        val s = JSONObject(c.getJSONObject("State").toString())
        val run = Engine.isRunning(c.getString("Id"))
        s.put("Running", run).put("Status", if (run) "running" else s.optString("Status")).put("Paused", false).put("Restarting", false)
            .put("OOMKilled", false).put("Dead", false).put("Error", "")
        if (c.optJSONObject("Healthcheck")?.let { Engine.healthArgv(it.optJSONArray("Test").strings()) } != null)
            s.put("Health", Engine.health(c.getString("Id"))?.toJson() ?: JSONObject().put("Status", "starting").put("FailingStreak", 0).put("Log", JSONArray()))
        return JSONObject().put("Id", c.getString("Id")).put("Name", "/" + c.getString("Name")).put("Created", isoFromEpoch(c.optLong("Created")))
            .put("Path", c.getString("Path")).put("Args", c.getJSONArray("Args")).put("State", s).put("Image", c.getString("ImageId"))
            .put("RestartCount", c.optInt("RestartCount")).put("Driver", "proot-copy").put("Platform", "linux").put("Mounts", mounts(c))
            .put("HostConfig", JSONObject().put("NetworkMode", c.optString("NetworkMode", "default")).put("AutoRemove", c.optBoolean("AutoRemove"))
                .put("RestartPolicy", JSONObject().put("Name", c.optString("RestartPolicy")).put("MaximumRetryCount", 0))
                .put("Binds", JSONArray(c.optJSONArray("Mounts").objects().map { "${it.optString("Name").ifEmpty { it.getString("Source") }}:${it.getString("Destination")}" })))
            .put("Config", JSONObject().put("Hostname", c.optString("Hostname", c.getString("Id").take(12))).put("Image", c.getString("Image")).put("Env", c.getJSONArray("Env"))
                .put("Cmd", c.getJSONArray("Args")).put("Entrypoint", JSONArray().put(c.getString("Path"))).put("WorkingDir", c.optString("WorkingDir"))
                .put("Tty", c.optBoolean("Tty")).put("OpenStdin", c.optBoolean("OpenStdin")).put("StdinOnce", c.optBoolean("StdinOnce"))
                .put("Healthcheck", c.optJSONObject("Healthcheck") ?: JSONObject.NULL)
                .put("AttachStdout", false).put("Labels", c.optJSONObject("Labels") ?: JSONObject()).put("ExposedPorts", c.optJSONObject("ExposedPorts") ?: JSONObject()))
            .put("NetworkSettings", networkSettings(c))
    }

    private fun statusText(c: JSONObject): String {
        val s = c.getJSONObject("State")
        return when {
            Engine.isRunning(c.getString("Id")) -> "Up " + ago(s.optString("StartedAt")) + when (Engine.health(c.getString("Id"))?.status) {
                "healthy" -> " (healthy)"; "unhealthy" -> " (unhealthy)"; "starting" -> " (health: starting)"; else -> ""
            }
            s.optString("Status") == "created" -> "Created"
            else -> "Exited (${s.optInt("ExitCode")}) ${ago(s.optString("FinishedAt"))} ago"
        }
    }

    // ---------------- HTTP plumbing ----------------

    private fun readRequest(input: InputStream): Req? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val h = readLine(input) ?: return null
            if (h.isEmpty()) break
            val i = h.indexOf(':'); if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        val stream: InputStream = if (headers["transfer-encoding"]?.contains("chunked") == true) ChunkedInput(input)
            else BoundedInput(input, headers["content-length"]?.toLongOrNull() ?: 0)
        // PUT carries archives (docker cp) of any size: handed over as a stream. Everything else is small JSON.
        val body = if (parts[0] == "PUT") ByteArray(0) else {
            val out = ByteArrayOutputStream(); val b = ByteArray(8192)
            while (true) { val n = stream.read(b); if (n < 0) break; out.write(b, 0, n); if (out.size() > MAX_BODY) throw ApiError(413, "corpo grande demais") }
            out.toByteArray()
        }
        val target = parts[1]
        val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        return Req(parts[0], URLDecoder.decode(target.substringBefore('?'), "UTF-8"), query, headers, body, input, stream)
    }

    /** Request body limited to Content-Length; the socket stays readable after it (hijacked streams). */
    private class BoundedInput(private val src: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = src.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

    /** HTTP/1.1 chunked transfer decoding (Go's client uses it for streamed bodies like docker cp). */
    private inner class ChunkedInput(private val src: InputStream) : InputStream() {
        private var left = 0L
        private var done = false
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (left == 0L) {
                val size = (readLine(src) ?: return -1.also { done = true }).substringBefore(';').trim().toLong(16)
                if (size == 0L) { while (!readLine(src).isNullOrEmpty()) Unit; done = true; return -1 }
                left = size
            }
            val n = src.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) { done = true; return -1 }
            left -= n
            if (left == 0L) readLine(src) // CRLF after each chunk
            return n
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 16 * 1024) throw ApiError(431, "cabeçalho grande demais")
            sb.append(c.toChar())
        }
    }

    private fun head(out: OutputStream, code: Int, type: String, length: Int?, extra: Map<String, String> = emptyMap()) {
        val sb = StringBuilder("HTTP/1.1 $code ${REASONS[code] ?: "OK"}\r\n")
        sb.append("Content-Type: $type\r\nApi-Version: $API_VERSION\r\nOstype: linux\r\nDocker-Experimental: false\r\nServer: PocketVPS\r\nConnection: close\r\n")
        if (length != null) sb.append("Content-Length: $length\r\n")
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        out.write(sb.append("\r\n").toString().toByteArray()); out.flush()
    }

    private fun json(out: OutputStream, code: Int, body: Any) = text(out, code, body.toString(), "application/json")
    private fun empty(out: OutputStream, code: Int) = head(out, code, "text/plain", 0)
    private fun text(out: OutputStream, code: Int, body: String, type: String = "text/plain; charset=utf-8") {
        val b = body.toByteArray(); head(out, code, type, b.size); out.write(b); out.flush()
    }

    companion object {
        const val API_VERSION = "1.41"
        private const val MAX_BODY = 4 shl 20
        private val REASONS = mapOf(200 to "OK", 201 to "Created", 204 to "No Content", 304 to "Not Modified", 400 to "Bad Request",
            401 to "Unauthorized", 404 to "Not Found", 409 to "Conflict", 413 to "Payload Too Large", 431 to "Request Header Fields Too Large",
            500 to "Internal Server Error", 501 to "Not Implemented")
    }
}

/** Docker multiplexed stream frame: [stream, 0, 0, 0, size(4 bytes BE)] + payload. */
fun dockerFrame(stream: Int, b: ByteArray, off: Int, len: Int): ByteArray {
    val f = ByteArray(8 + len)
    f[0] = stream.toByte()
    f[4] = (len ushr 24).toByte(); f[5] = (len ushr 16).toByte(); f[6] = (len ushr 8).toByte(); f[7] = len.toByte()
    System.arraycopy(b, off, f, 8, len)
    return f
}

fun String?.truthy() = this == "1" || this.equals("true", ignoreCase = true)

private val ISO = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }

fun epoch(iso: String): Long = runCatching { synchronized(ISO) { ISO.parse(iso.take(19))!!.time / 1000 } }.getOrDefault(0)
fun isoFromEpoch(sec: Long): String = synchronized(ISO) { ISO.format(java.util.Date(sec * 1000)) } + "Z"

/** "5 minutes" style duration since an ISO timestamp, like the docker CLI. */
fun ago(iso: String): String {
    val sec = (System.currentTimeMillis() / 1000 - epoch(iso)).coerceAtLeast(0)
    return when {
        sec < 60 -> "$sec seconds"
        sec < 3600 -> "${sec / 60} minutes"
        sec < 86400 -> "${sec / 3600} hours"
        else -> "${sec / 86400} days"
    }
}
