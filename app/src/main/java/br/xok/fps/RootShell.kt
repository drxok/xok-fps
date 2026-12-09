package br.xok.fps

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.BufferedWriter

/**
 * Um shell que fica aberto para rodar vários comandos: usa root (su) se existir
 * e, se não, o Shizuku (shell do ADB).
 */
object RootShell {
    private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    /** "root", "Shizuku" ou "nenhum". */
    @Volatile var label = "nenhum"
        private set

    fun shizukuRunning(): Boolean =
        try {
            Shizuku.pingBinder()
        } catch (e: Throwable) {
            false
        }

    fun shizukuGranted(): Boolean =
        try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: Throwable) {
            false
        }

    fun requestShizuku() {
        try {
            Shizuku.requestPermission(1001)
        } catch (e: Throwable) {
        }
    }

    private fun newShizukuProcess(): Process {
        val m =
            Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java,
            )
        m.isAccessible = true
        return m.invoke(null, arrayOf("sh"), null, null) as Process
    }

    /** Abre o processo e confere quem somos (uid 0 = root, 2000 = shell do Shizuku). */
    private fun open(shizuku: Boolean): Boolean {
        return try {
            val p = if (shizuku) newShizukuProcess() else ProcessBuilder("su").redirectErrorStream(true).start()
            proc = p
            writer = p.outputStream.bufferedWriter()
            reader = p.inputStream.bufferedReader()
            val out = raw("exec 2>&1\nid -u")
            val uid = out.trim()
            val ok = if (shizuku) uid == "0" || uid == "2000" else uid == "0"
            if (ok) {
                label = if (shizuku) "Shizuku" else "root"
            } else {
                close()
            }
            ok
        } catch (e: Throwable) {
            close()
            false
        }
    }

    private fun raw(cmd: String): String {
        val w = writer!!
        val r = reader!!
        w.write(cmd + "\necho __END__\n")
        w.flush()
        val sb = StringBuilder()
        while (true) {
            val line = r.readLine() ?: break
            if (line == "__END__") break
            sb.append(line).append('\n')
        }
        return sb.toString()
    }

    /** Último modo que funcionou, para não tentar o outro a cada reconexão. */
    private var lastMode = ""

    @Volatile var lastError = ""
        private set

    private fun alive(): Boolean =
        try {
            proc?.isAlive == true
        } catch (e: Throwable) {
            false
        }

    @Synchronized
    private fun connect(): Boolean {
        if (alive()) return true
        val shizukuOk = shizukuRunning() && shizukuGranted()
        if (lastMode == "Shizuku" && shizukuOk && open(true)) {
            lastError = ""
            return true
        }
        if (open(false)) {
            lastMode = "root"
            lastError = ""
            return true
        }
        if (shizukuOk && open(true)) {
            lastMode = "Shizuku"
            lastError = ""
            return true
        }
        label = "nenhum"
        lastError = if (!shizukuRunning()) "Shizuku não está rodando" else if (!shizukuGranted()) "Shizuku sem permissão" else "sem acesso"
        return false
    }

    /** Derruba o shell se um comando travar (sem esperar o lock). */
    private fun kill() {
        try {
            proc?.destroy()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun run(cmd: String): String {
        val dog =
            Thread {
                try {
                    Thread.sleep(7000)
                    lastError = "comando demorou mais de 7s"
                    kill()
                } catch (_: InterruptedException) {
                }
            }
        return try {
            if (!connect()) return ""
            dog.start()
            val out = raw(cmd)
            if (out.isEmpty()) {
                lastError = "resposta vazia"
                close()
            }
            out
        } catch (e: Throwable) {
            lastError = e.toString()
            close()
            ""
        } finally {
            dog.interrupt()
        }
    }

    @Synchronized
    fun available(): Boolean {
        val uid = run("id -u").trim()
        return uid == "0" || uid == "2000"
    }

    @Synchronized
    fun close() {
        try {
            proc?.destroy()
        } catch (_: Throwable) {
        }
        proc = null
        writer = null
        reader = null
    }
}
