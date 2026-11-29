package dev.pocketvps

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Half-close-safe tunnel for USB. `adb forward` tears the whole stream down when the PC side half-closes,
 * and the docker CLI half-closes right after attach/exec. So the PC proxy (tools/pvtunnel) never half-closes
 * the adb link: it wraps each connection in frames [type:1][len:4 BE][payload], type 0 = data, 1 = EOF.
 * Here the frames are unwrapped onto a loopback connection to the Docker API, where EOF becomes a real
 * shutdownOutput(). Bound to 127.0.0.1 only: reachable through adb, and the API behind it still needs the token.
 */
class UsbTunnel(private val apiPort: Int, private val port: Int = PORT) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        val s = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) }
        server = s
        Thread({
            while (!s.isClosed) {
                val sock = runCatching { s.accept() }.getOrNull() ?: break
                pool.execute { runCatching { sock.use { handle(it) } } }
            }
        }, "pv-usb-tunnel").apply { isDaemon = true }.start()
    }

    fun stop() { runCatching { server?.close() }; pool.shutdownNow() }

    private fun handle(tunnel: Socket) {
        Socket(InetAddress.getByName("127.0.0.1"), apiPort).use { api ->
            val tin = DataInputStream(BufferedInputStream(tunnel.getInputStream()))
            val tout = tunnel.getOutputStream()
            val lock = Any()
            val up = Thread {
                val buf = ByteArray(32 * 1024)
                runCatching {
                    while (true) {
                        val n = api.getInputStream().read(buf); if (n < 0) break
                        synchronized(lock) { writeFrame(tout, 0, buf, n) }
                    }
                    synchronized(lock) { writeFrame(tout, 1, buf, 0) }
                }
            }.apply { isDaemon = true; start() }
            runCatching {
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val type = tin.read(); if (type < 0) break
                    var len = tin.readInt()
                    if (len < 0 || len > MAX_FRAME) break
                    if (type == 1) { api.shutdownOutput(); continue }
                    while (len > 0) {
                        val n = tin.read(buf, 0, minOf(len, buf.size)); if (n < 0) return@runCatching
                        api.getOutputStream().write(buf, 0, n); len -= n
                    }
                    api.getOutputStream().flush()
                }
            }
            // The PC closed the tunnel (both directions done, or it went away): unblock the reader.
            runCatching { api.close() }
            up.join(5000)
        }
    }

    private fun writeFrame(out: OutputStream, type: Int, b: ByteArray, n: Int) {
        out.write(byteArrayOf(type.toByte(), (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        if (n > 0) out.write(b, 0, n)
        out.flush()
    }

    companion object {
        const val PORT = 2376
        private const val MAX_FRAME = 1 shl 20
    }
}
