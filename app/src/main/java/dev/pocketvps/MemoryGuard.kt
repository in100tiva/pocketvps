package dev.pocketvps

import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * When RAM runs out, Android's lmkd kills the whole app, and with it every container. Shortly before
 * that, this ends the heaviest helper process tree instead (a headless browser, a build, a test server),
 * so the containers' main processes, the Docker API and the tunnel survive.
 */
object MemoryGuard {
    class P(val ppid: Int, val name: String, val rssKb: Long)

    private val LAUNCHERS = setOf("sh", "libproot.so", "libpvpty.so")
    private const val MIN_VICTIM_KB = 50L * 1024

    /**
     * Picks the helper tree to kill, or null. Protected: the app, each launcher (sh/proot/pvpty) it
     * started and the first guest process under it (the container's or exec's main process).
     * Candidates are the subtrees right under a main process, plus orphans (ppid 1) of our uid.
     */
    fun pickVictim(procs: Map<Int, P>, self: Int): List<Int>? {
        val children = procs.entries.groupBy({ it.value.ppid }, { it.key })
        val mains = HashSet<Int>()
        val queue = ArrayDeque(children[self].orEmpty())
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            if (procs[p]?.name in LAUNCHERS) queue += children[p].orEmpty() else mains += p
        }
        fun tree(p: Int): List<Int> = listOf(p) + children[p].orEmpty().flatMap(::tree)
        val roots = mains.flatMap { children[it].orEmpty() } + children[1].orEmpty()
        return roots.map(::tree).maxByOrNull { t -> t.sumOf { procs[it]?.rssKb ?: 0 } }
            ?.takeIf { t -> t.sumOf { procs[it]?.rssKb ?: 0 } >= MIN_VICTIM_KB }
    }

    /** Our uid's processes (Android hides the others' in /proc). */
    private fun snapshot(): Map<Int, P> {
        val pageKb = Os.sysconf(OsConstants._SC_PAGESIZE) / 1024
        return File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { f ->
            runCatching {
                val stat = File(f, "stat").readText()
                val rest = stat.substringAfterLast(')').trim().split(' ')
                val pages = File(f, "statm").readText().split(' ')[1].toLong()
                f.name.toInt() to P(rest[1].toInt(), stat.substringAfter('(').substringBeforeLast(')'), pages * pageKb)
            }.getOrNull()
        }.toMap()
    }

    private fun meminfo(): Map<String, Long> = File("/proc/meminfo").readLines()
        .associate { it.substringBefore(':') to (it.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0) }

    /** Polls every 2 s; acts after 4 s below 10% of RAM available. Runs forever on its own thread. */
    fun run(onKill: (name: String, mb: Long) -> Unit) {
        // shortcut: fixed 10% MemAvailable threshold (lmkd's PSI signal is not readable by apps); tune per device if it fires too early/late
        var low = 0
        while (true) {
            Thread.sleep(2000)
            val m = runCatching { meminfo() }.getOrNull() ?: continue
            low = if ((m["MemAvailable"] ?: continue) < (m["MemTotal"] ?: continue) / 10) low + 1 else 0
            if (low < 2) continue
            val procs = snapshot()
            val victim = pickVictim(procs, Os.getpid()) ?: continue
            // comm can be a thread name ("MainThread" for node), so show argv[0] of the tree's root (read before the kill).
            val name = runCatching { File("/proc/${victim.first()}/cmdline").readText().substringBefore('\u0000').substringAfterLast('/') }
                .getOrNull()?.ifEmpty { null } ?: procs[victim.first()]?.name ?: "?"
            victim.forEach { runCatching { Os.kill(it, OsConstants.SIGKILL) } }
            val mb = victim.sumOf { procs[it]?.rssKb ?: 0 } / 1024
            android.util.Log.w("PocketVPS", "memory guard: killed $name tree ${victim} ($mb MB), MemAvailable ${m["MemAvailable"]} kB")
            onKill(name, mb)
            low = 0
            Thread.sleep(8000) // let the kernel reclaim before judging again
        }
    }
}
