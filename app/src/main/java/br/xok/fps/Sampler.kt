package br.xok.fps

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

data class Sample(
    val pkg: String?,
    val fps: Int,
    val low1: Int,
    val cpu: Int,
    val gameCpu: Int,
    val gpu: Int,
    val ramUsedMb: Int,
    val ramTotalMb: Int,
    val gameRamMb: Int,
    val tempC: Float,
    val cpuMhz: List<Int> = emptyList(),
    val gpuMhz: Int = 0,
    val api: String = "",
    val ok: Boolean = true,
)

/** Lê FPS (via SurfaceFlinger), CPU, GPU, RAM e temperatura usando root. */
class Sampler(private val context: Context) {
    private var layer: String? = null
    private var layerPkg: String? = null
    private var prevNewest = 0L
    private val intervals = ArrayDeque<Long>()
    private var lastCpuTotal = 0L
    private var lastCpuIdle = 0L
    private var lastProcTicks = 0L
    private var lastPid = ""
    private var lastForegroundAt = 0L
    private var foreground: String? = null
    private var searchWait = 3
    private var zeroTicks = 0
    private var last: Sample? = null
    private var apiPid = ""
    private var apiText = ""
    private var apiTries = 0

    /** Lista as bibliotecas gráficas/engine carregadas pelo processo do jogo. */
    private fun gfxLibs(pid: String): List<String> {
        if (pid.isEmpty()) return emptyList()
        val out = RootShell.run(
            "grep -E 'libvulkan|vulkan\\.|libGLES|libEGL|libANGLE|libdawn|libunity|libil2cpp|libUE4|libUnreal|libgodot|libgdx|libcocos|libflutter|libyoyo|libSDL|libmonogame|libhwui' /proc/$pid/maps 2>/dev/null | awk '{print \$6}' | sed 's#.*/##' | sort -u"
        )
        return out.lines().map { it.trim() }.filter { it.endsWith(".so") }
    }

    /** Sem root o shell não lê /proc/PID/maps: usa as bibliotecas nativas dentro do APK instalado. */
    private fun apkLibs(pkg: String): List<String> {
        val out = RootShell.run(
            "p=\$(pm path $pkg | head -1 | sed 's/package://; s#/[^/]*$##'); ls \"\$p\"/lib/*/ 2>/dev/null"
        )
        return out.lines().map { it.trim() }.filter { it.endsWith(".so") }.distinct()
    }

    /** Deduz a API gráfica (Vulkan / OpenGL ES) e a engine pelas bibliotecas carregadas. */
    private fun classify(libs: List<String>): String {
        if (libs.isEmpty()) return ""
        fun has(p: String) = libs.any { it.contains(p, true) }
        val vulkan = has("libvulkan")
        val gl = has("libGLES") || has("libEGL")
        val api = when {
            has("libdawn") -> "WebGPU/Dawn"
            vulkan -> "Vulkan"
            gl -> "OpenGL ES"
            else -> ""
        }
        val engine = when {
            has("libunity") || has("libil2cpp") -> "Unity"
            has("libUE4") || has("libUnreal") -> "Unreal"
            has("libgodot") -> "Godot"
            has("libyoyo") -> "GameMaker"
            has("libgdx") -> "libGDX"
            has("libcocos") -> "Cocos"
            has("libflutter") -> "Flutter"
            has("libSDL") -> "SDL"
            else -> ""
        }
        return listOf(api, engine).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** Último recurso sem root: procura no logcat do jogo menções a Vulkan / OpenGL ES. */
    private fun logApi(pid: String): String {
        if (pid.isEmpty()) return ""
        val out = RootShell.run("logcat -d -v brief --pid=$pid 2>/dev/null | grep -i -E 'vulkan|opengl es|GLES|Renderer:' | tail -40")
        val low = out.lowercase()
        val vk = Regex("vulkan (version|device|api|renderer|physical)|using vulkan|graphics ?api.*vulkan|renderer:.*vulkan|vkcreateinstance").containsMatchIn(low)
        val gl = Regex("opengl es [0-9]|gles ?[23]|renderer:.*(adreno|mali|powervr)|using opengl").containsMatchIn(low)
        return when {
            vk -> "Vulkan (log)"
            gl -> "OpenGL ES (log)"
            else -> ""
        }
    }

    private fun detectApi(pid: String, pkg: String?): String {
        if (pid.isEmpty()) {
            apiPid = ""
            apiText = ""
            return ""
        }
        if (pid != apiPid) {
            apiPid = pid
            apiText = ""
            apiTries = 0
        }
        // o jogo carrega a API aos poucos: continua tentando por um tempo
        if ((apiText.isEmpty() || !apiText.contains("Vulkan")) && apiTries < 30) {
            if (apiText.isEmpty() || apiTries % 5 == 0) {
                var libs = gfxLibs(pid)
                if (libs.isEmpty() && pkg != null) libs = apkLibs(pkg)
                var t = classify(libs)
                if (!t.contains("Vulkan") && !t.contains("OpenGL")) {
                    val l = logApi(pid)
                    if (l.isNotEmpty()) t = listOf(l, t).filter { it.isNotEmpty() }.joinToString(" · ")
                }
                apiText = t.ifEmpty { apiText }
            }
            apiTries++
        }
        return apiText
    }

    /** Todos os intervalos entre quadros da sessão, para o 1% low geral. */
    val all = LongList()

    private fun foregroundPackage(fixed: String?): String? {
        if (!fixed.isNullOrEmpty()) return fixed
        val now = System.currentTimeMillis()
        if (now - lastForegroundAt < 1500 && foreground != null) return foreground
        lastForegroundAt = now
        val out = RootShell.run("dumpsys window | grep mCurrentFocus")
        val m = Regex("u\\d+ ([A-Za-z0-9_.]+)/").find(out)
        var pkg = m?.groupValues?.get(1)
        if (pkg == null) {
            val out2 = RootShell.run("dumpsys activity activities | grep -E 'mResumedActivity|ResumedActivity' | head -1")
            pkg = Regex("u\\d+ ([A-Za-z0-9_.]+)/").find(out2)?.groupValues?.get(1)
        }
        if (pkg != null && pkg != context.packageName && pkg != "com.android.systemui" && !pkg.contains("launcher")) {
            foreground = pkg
        }
        return foreground
    }

    private fun latencyCmd(name: String) = "dumpsys SurfaceFlinger --latency '${name.replace("'", "")}'"

    private fun parseStamps(out: String): List<Long> {
        val stamps = ArrayList<Long>()
        for (line in out.lines().drop(1)) {
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size < 3) continue
            val t = cols[1].toLongOrNull() ?: continue
            if (t <= 0L || t == Long.MAX_VALUE) continue
            stamps.add(t)
        }
        return stamps
    }

    private fun candidates(pkg: String): List<String> =
        RootShell.run("dumpsys SurfaceFlinger --list").lines().map { it.trim() }.filter {
            it.isNotEmpty() && it.contains(pkg) && !it.startsWith("Background for") &&
                !it.startsWith("Bounds for") && !it.startsWith("Dim")
        }

    /** Testa cada camada do app (com e sem "#0") e fica com a que tem quadros mais recentes. */
    private fun findLayer(pkg: String): String? {
        var best: String? = null
        var bestNewest = 0L
        for (c in candidates(pkg).take(5)) {
            for (n in listOf(c, c.replace(Regex("#\\d+$"), "")).distinct()) {
                val st = parseStamps(RootShell.run(latencyCmd(n)))
                if (st.size >= 2 && st.last() > bestNewest) {
                    bestNewest = st.last()
                    best = n
                }
            }
        }
        return best
    }

    /** Texto para conferir o que o app está vendo (para copiar e mandar). */
    fun diagnose(fixed: String?): String {
        val sb = StringBuilder()
        val t0 = System.currentTimeMillis()
        val uid = RootShell.run("id").trim()
        sb.append("Acesso: ${RootShell.label} | ${System.currentTimeMillis() - t0} ms | $uid\n")
        if (RootShell.lastError.isNotEmpty()) sb.append("Último erro: ${RootShell.lastError}\n")
        val pkg = foregroundPackage(fixed)
        sb.append("Jogo: ${pkg ?: "(nenhum — escolha o jogo na lista)"}\n\n")
        if (pkg == null) {
            sb.append("Camadas do sistema:\n")
            sb.append(RootShell.run("dumpsys SurfaceFlinger --list").lines().take(60).joinToString("\n"))
            return sb.toString()
        }
        sb.append("Android: ${RootShell.run("getprop ro.build.version.release").trim()} (SDK ${RootShell.run("getprop ro.build.version.sdk").trim()})\n")
        val all = RootShell.run("dumpsys SurfaceFlinger --list").lines().map { it.trim() }.filter { it.isNotEmpty() }
        sb.append("Camadas no sistema: ${all.size}\n")
        val c = candidates(pkg)
        sb.append("Camadas do jogo (${c.size}):\n")
        for (n in c.take(8)) {
            sb.append("• $n\n")
            val out = RootShell.run(latencyCmd(n))
            val lines = out.lines().filter { it.isNotBlank() }
            sb.append("  linhas: ${lines.size}, válidas: ${parseStamps(out).size}\n")
            sb.append(lines.take(4).joinToString("\n") { "  $it" }).append("\n")
        }
        if (c.isEmpty()) {
            sb.append("Primeiras camadas do sistema:\n")
            sb.append(all.take(25).joinToString("\n") { "  $it" }).append("\n")
        }
        sb.append("\nEscolhida: ${layer ?: findLayer(pkg) ?: "nenhuma"}\n")
        val ts = RootShell.run("dumpsys SurfaceFlinger --timestats -dump | grep -E 'layerName|totalFrames|averageFPS' | grep -A2 '$pkg' | head -12")
        sb.append("timestats:\n${ts.ifBlank { "  (vazio)" }}\n")
        val t1 = System.currentTimeMillis()
        val one = sample(fixed)
        sb.append("\nUma leitura (${System.currentTimeMillis() - t1} ms): ok=${one.ok} fps=${one.fps} cpu=${one.cpu}% gpu=${one.gpu}% ")
        sb.append("ram=${one.ramUsedMb}/${one.ramTotalMb}MB cpuMHz=${one.cpuMhz} gpuMHz=${one.gpuMhz}\n")
        val dpid = RootShell.run("pidof $pkg | cut -d' ' -f1").trim()
        var libs = gfxLibs(dpid)
        val viaApk = libs.isEmpty()
        if (viaApk) libs = apkLibs(pkg)
        sb.append("pid do jogo: ${dpid.ifEmpty { "(não está rodando)" }} | leitura das bibliotecas: ${if (viaApk) "pelo APK (sem acesso ao processo)" else "do processo"}\n")
        sb.append("logcat API: ${logApi(dpid).ifEmpty { "(nada)" }}\n")
        sb.append("gpu stats: ${RootShell.run("dumpsys gpu 2>&1 | grep -i -A8 '$pkg' | head -14").ifBlank { "(vazio)" }}\n")
        sb.append("API gráfica: ${classify(libs).ifEmpty { "não detectada" }}\nBibliotecas: ${libs.joinToString(" ")}\n")
        sb.append("kgsl: ${RootShell.run("ls /sys/class/kgsl/kgsl-3d0 2>&1 | head -30").replace("\n", " ").take(300)}\n")
        sb.append("devfreq: ${RootShell.run("ls /sys/class/devfreq 2>&1").replace("\n", " ").take(200)}\n")
        sb.append("gpubusy: ${RootShell.run("cat /sys/class/kgsl/kgsl-3d0/gpubusy 2>&1").trim().take(80)}\n")
        return sb.toString()
    }

    private var tsEnabled = false
    private val tsLast = HashMap<String, Long>()
    private var tsLastAt = 0L

    /** Segundo método: conta os quadros apresentados por camada (dumpsys --timestats). */
    private fun timestatsFps(pkg: String): Int {
        if (!tsEnabled) {
            RootShell.run("dumpsys SurfaceFlinger --timestats -enable")
            tsEnabled = true
        }
        val out = RootShell.run("dumpsys SurfaceFlinger --timestats -dump | grep -E 'layerName|totalFrames'")
        val now = System.currentTimeMillis()
        var name: String? = null
        val cur = HashMap<String, Long>()
        for (line in out.lines()) {
            val t = line.trim()
            if (t.startsWith("layerName")) {
                name = t.substringAfter("=").trim()
            } else if (t.startsWith("totalFrames") && name != null) {
                val n = t.substringAfter("=").trim().toLongOrNull() ?: continue
                if (name.contains(pkg)) cur[name] = n
            }
        }
        var fps = 0
        if (tsLastAt != 0L && now > tsLastAt) {
            var best = 0L
            for ((k, v) in cur) {
                val d = v - (tsLast[k] ?: v)
                if (d > best) best = d
            }
            fps = Math.round(best * 1000.0 / (now - tsLastAt)).toInt()
        }
        tsLast.clear()
        tsLast.putAll(cur)
        tsLastAt = now
        return fps
    }

    fun sample(fixedPkg: String?): Sample {
        val pkg = foregroundPackage(fixedPkg)
        if (pkg != layerPkg) {
            layerPkg = pkg
            layer = null
            prevNewest = 0L
            intervals.clear()
        }
        if (pkg != null && layer == null && searchWait++ >= 3) {
            layer = findLayer(pkg)
            searchWait = 0
        }

        val sf =
            if (layer != null) "dumpsys SurfaceFlinger --latency '${layer!!.replace("'", "")}'" else "echo"
        val pidCmd = if (pkg != null) "pid=\$(pidof $pkg | cut -d' ' -f1)" else "pid="
        val cmd =
            "$sf; echo @@; head -1 /proc/stat; echo @@; " +
                "(cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage || cat /sys/class/kgsl/kgsl-3d0/gpubusy) 2>/dev/null; echo @@; " +
                "grep -E 'MemTotal|MemAvailable' /proc/meminfo; echo @@; " +
                "$pidCmd; echo \$pid; cat /proc/\$pid/stat 2>/dev/null; echo @@; " +
                "grep VmRSS /proc/\$pid/status 2>/dev/null; echo @@; " +
                "for f in /sys/devices/system/cpu/cpu[0-9]*; do echo \$(cat \$f/cpufreq/scaling_cur_freq 2>/dev/null || echo 0); done; echo @@; " +
                "cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null || cat /sys/class/kgsl/kgsl-3d0/devfreq/cur_freq 2>/dev/null || " +
                "cat /sys/class/devfreq/*kgsl*/cur_freq 2>/dev/null | head -1 || cat /sys/class/devfreq/*gpu*/cur_freq 2>/dev/null | head -1"
        val raw = RootShell.run(cmd)
        if (raw.isBlank()) {
            return (last ?: Sample(pkg, 0, 0, 0, 0, 0, 0, 0, 0, 0f)).copy(pkg = pkg, ok = false)
        }
        val parts = raw.split("@@\n")
        fun part(i: Int) = parts.getOrNull(i) ?: ""

        // FPS
        var fps = 0
        val stamps = parseStamps(part(0))
        if (stamps.isNotEmpty()) {
            val newest = stamps.last()
            val fresh = stamps.filter { it > prevNewest }
            if (prevNewest != 0L && newest > prevNewest) {
                var prev = prevNewest
                for (t in fresh) {
                    val d = t - prev
                    if (d in 1..500_000_000L) {
                        intervals.addLast(d)
                        all.add(d)
                    }
                    prev = t
                }
                while (intervals.size > 900) intervals.removeFirst()
                fps = Math.round(fresh.size * 1e9 / (newest - prevNewest)).toInt()
            } else if (prevNewest == 0L) {
                fps = stamps.count { it > newest - 1_000_000_000L }
            }
            prevNewest = maxOf(prevNewest, newest)
        }
        if (fps == 0 && layer == null && pkg != null) fps = timestatsFps(pkg)
        if (fps == 0 && layer != null) {
            if (++zeroTicks >= 8) {
                layer = null
                zeroTicks = 0
                searchWait = 3
            }
        } else {
            zeroTicks = 0
        }
        var low1 = 0
        if (intervals.size >= 20) {
            val sorted = intervals.sorted()
            val idx = (sorted.size * 0.99).toInt().coerceAtMost(sorted.size - 1)
            low1 = Math.round(1e9 / sorted[idx]).toInt()
        }

        // CPU total
        var cpu = 0
        var dTotal = 0L
        val cpuNums = part(1).trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (cpuNums.size >= 5) {
            val total = cpuNums.take(8).sum()
            val idle = cpuNums[3] + cpuNums[4]
            dTotal = total - lastCpuTotal
            val dIdle = idle - lastCpuIdle
            if (lastCpuTotal != 0L && dTotal > 0) cpu = (100 * (dTotal - dIdle) / dTotal).toInt()
            lastCpuTotal = total
            lastCpuIdle = idle
        }

        // GPU
        val gpuNums = Regex("\\d+").findAll(part(2)).mapNotNull { it.value.toLongOrNull() }.toList()
        val gpu =
            if (gpuNums.size >= 2 && gpuNums[1] > 0) (100 * gpuNums[0] / gpuNums[1]).toInt()
            else gpuNums.firstOrNull()?.toInt() ?: 0

        // RAM
        var totalKb = 0L
        var availKb = 0L
        for (line in part(3).lines()) {
            val n = Regex("\\d+").find(line)?.value?.toLongOrNull() ?: continue
            if (line.startsWith("MemTotal")) totalKb = n else if (line.startsWith("MemAvailable")) availKb = n
        }

        // processo do jogo
        val procLines = part(4).lines()
        val pid = procLines.firstOrNull()?.trim() ?: ""
        var gameCpu = 0
        val statLine = procLines.getOrNull(1) ?: ""
        val close = statLine.lastIndexOf(')')
        if (pid.isNotEmpty() && close > 0) {
            val f = statLine.substring(close + 2).split(" ")
            val ticks = (f.getOrNull(11)?.toLongOrNull() ?: 0L) + (f.getOrNull(12)?.toLongOrNull() ?: 0L)
            if (pid == lastPid && lastProcTicks != 0L && dTotal > 0) {
                gameCpu = (100 * (ticks - lastProcTicks) / dTotal).toInt().coerceIn(0, 100)
            }
            lastProcTicks = ticks
            lastPid = pid
        } else {
            lastPid = ""
            lastProcTicks = 0L
        }
        val api = detectApi(pid, pkg)
        val gameRam = (Regex("\\d+").find(part(5))?.value?.toLongOrNull() ?: 0L) / 1024

        // frequências
        val cpuMhz = part(6).lines().mapNotNull { it.trim().toLongOrNull() }.map { (it / 1000).toInt() }
        var gpuHz = Regex("\\d+").find(part(7))?.value?.toLongOrNull() ?: 0L
        if (gpuHz in 1..2_000_000) gpuHz *= 1000 // alguns aparelhos informam em kHz
        val gpuMhz = (gpuHz / 1_000_000).toInt()

        // temperatura (bateria)
        val bat = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f

        val result = Sample(
            pkg = pkg,
            fps = fps,
            low1 = low1,
            cpu = cpu.coerceIn(0, 100),
            gameCpu = gameCpu,
            gpu = gpu.coerceIn(0, 100),
            ramUsedMb = ((totalKb - availKb) / 1024).toInt(),
            ramTotalMb = (totalKb / 1024).toInt(),
            gameRamMb = gameRam.toInt(),
            tempC = temp,
            cpuMhz = cpuMhz,
            gpuMhz = gpuMhz,
            api = api,
        )
        last = result
        return result
    }
}

/** Lista simples de Long (evita guardar milhares de objetos). */
class LongList {
    private var data = LongArray(4096)
    var size = 0
        private set

    fun add(v: Long) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = v
    }

    fun percentile(p: Double): Long {
        if (size == 0) return 0L
        val copy = data.copyOf(size)
        copy.sort()
        return copy[(size * p).toInt().coerceAtMost(size - 1)]
    }
}
