package com.surfwhack.tv.data

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * A tiny web server, running only while the Backup screen is open, so a phone or computer
 * on the same Wi-Fi can download a backup file or upload one to restore.
 *
 * Every URL includes a random code shown on the TV, so other devices on the network
 * can't stumble onto it.
 */
class BackupServer(
    private val makeBackup: () -> String,
    /** Called on a background thread with the uploaded JSON; returns a short summary or throws. */
    private val restore: (String) -> String,
) {
    val code: String = (1..6).map { "abcdefghjkmnpqrstuvwxyz23456789"[SecureRandom().nextInt(31)] }.joinToString("")
    private var server: ServerSocket? = null
    var port = 0; private set

    fun start() {
        val s = runCatching { ServerSocket(8080) }.getOrElse { ServerSocket(0) }
        server = s
        port = s.localPort
        thread(name = "backup-server", isDaemon = true) {
            while (!s.isClosed) {
                val client = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { handle(client) }; runCatching { client.close() } }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    /** Addresses to show, e.g. http://192.168.1.20:8080/abc123/ (Wi-Fi/Ethernet first, not VPN). */
    fun urls(): List<String> {
        val addrs = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress } }
            .map { it.hostAddress }
            .distinct()
        return addrs.map { "http://$it:$port/$code/" }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 15_000
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1].substringBefore('?')
        var length = 0
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) length = h.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        val base = "/$code/"
        when {
            !path.startsWith(base) -> send(out, 404, "text/plain", "Not found")
            method == "GET" && path == base -> send(out, 200, "text/html; charset=utf-8", PAGE)
            method == "GET" && path == base + "surfwhack-backup.json" ->
                send(out, 200, "application/json", makeBackup(), "Content-Disposition: attachment; filename=\"surfwhack-backup.json\"\r\n")
            method == "POST" && path == base + "restore" -> {
                if (length <= 0 || length > 30_000_000) { send(out, 400, "text/plain", "Empty or too large"); return }
                val body = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = input.read(body, read, length - read)
                    if (n < 0) break
                    read += n
                }
                val result = runCatching { restore(String(body, 0, read, Charsets.UTF_8)) }
                result.fold(
                    { send(out, 200, "text/plain; charset=utf-8", it) },
                    { send(out, 400, "text/plain; charset=utf-8", "Couldn't restore: ${it.message}") },
                )
            }
            else -> send(out, 404, "text/plain", "Not found")
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
            if (buf.size() > 8192) return null
        }
    }

    private fun send(out: OutputStream, status: Int, type: String, body: String, extraHeaders: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; else -> "Not Found" }
        out.write(
            ("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n$extraHeaders\r\n").toByteArray()
        )
        out.write(bytes)
        out.flush()
    }

    companion object {
        private val PAGE = """
            <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>SurfWhack backup</title>
            <style>body{font-family:system-ui,sans-serif;max-width:32rem;margin:2rem auto;padding:0 1rem;background:#111;color:#eee}
            a.button,button{display:inline-block;background:#ff4500;color:#fff;border:0;border-radius:.5rem;padding:.8rem 1.2rem;font-size:1rem;text-decoration:none}
            section{background:#1c1e24;border-radius:.75rem;padding:1rem 1.25rem;margin:1rem 0}#msg{margin-top:.75rem}</style></head>
            <body><h1>SurfWhack backup</h1>
            <section><h2>Save</h2><p>Your favourites, follows and hidden list as one file.</p>
            <a class="button" href="surfwhack-backup.json">Download backup</a></section>
            <section><h2>Restore</h2><p>Pick a backup file. It's merged with what's on the TV; nothing is deleted.</p>
            <input type="file" id="f" accept=".json,application/json"><p><button id="go">Restore</button></p><div id="msg"></div></section>
            <script>
            document.getElementById('go').onclick=async()=>{const f=document.getElementById('f').files[0];const m=document.getElementById('msg');
            if(!f){m.textContent='Choose a file first.';return}m.textContent='Uploading…';
            try{const r=await fetch('restore',{method:'POST',body:await f.text()});m.textContent=await r.text()}catch(e){m.textContent='Failed: '+e}};
            </script></body></html>
        """.trimIndent()
    }
}
