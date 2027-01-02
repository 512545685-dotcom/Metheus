package dev.kroma.open

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object ApiServer {
    @Volatile var bridgeEtaMs: Long? = null

    const val DEFAULT_PORT = 8081
    private val NON_MODEL_DIRS = setOf(
        "lora", "custom", "custom_models", "onnx", "tok", "sam",
        "krea_bundle", "anima_bundle", "moss_bundle", "plamo", "tags"
    )
    private var server: ServerSocket? = null
    private var runner: Thread? = null

    @Volatile var port = DEFAULT_PORT
    @Volatile var running = false
    @Volatile private var doneAt = 0L
    @Volatile private var genInfo: String? = null

    @Volatile private var active: MainActivity.Job? = null
    @Volatile var phase: String = ""        // queued/encoding/refiner/modulations/sampling/decoding/saving
    @Volatile var phaseDetail: String = ""  // e.g. "3/32"
    @Volatile private var lastFile: File? = null
    @Volatile private var lastError: String? = null
    private var latch: CountDownLatch? = null

    // ── ComfyUI 简单工作流：异步队列 / history / 图片 ──
    private val comfyLock = Any()
    private val comfyPending = java.util.ArrayDeque<ComfyJob>()
    private val comfyHistory = LinkedHashMap<String, JSONObject>()
    private val comfyFiles = LinkedHashMap<String, File>()
    private var comfyWorker: Thread? = null
    private var comfyNumber = 0
    private var comfyRunning: ComfyJob? = null

    private class ComfyJob(val id: String, val nodeId: String, val prefix: String, val job: MainActivity.Job, val graph: JSONObject, val number: Int)
    private class ComfyFail(val nodeErrors: JSONObject, msg: String) : Exception(msg)
    private class ComfySpec(val job: MainActivity.Job, val nodeId: String, val prefix: String)

    /** 局域网开放：监听 0.0.0.0（同一 Wi-Fi 下别的设备也能连）；默认只监听 127.0.0.1 */
    @Volatile var lan = false
        private set

    fun start(ctx: Context) {
        if (running) return
        val pr = ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE)
        val p = pr.getInt("api_port", DEFAULT_PORT)
        port = if (p in 1024..65535) p else DEFAULT_PORT
        lan = pr.getBoolean("api_lan", false)
        try {
            server = ServerSocket(port, 16, InetAddress.getByName(if (lan) "0.0.0.0" else "127.0.0.1"))
        } catch (e: Exception) {
            Logs.add("api: port $port is busy (${e.message})")
            return
        }
        running = true
        runner = Thread {
            while (running) {
                val s = try { server!!.accept() } catch (e: Exception) {
                    if (running) Logs.add("api: accept loop ended (${e.message}) — API 已停止接收，重启 App 恢复")
                    break
                }
                Thread {
                    runCatching { handle(ctx, s) }
                        .onFailure { Logs.add("api: handler error: ${it.message}") }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
        Logs.add("api: listening on ${if (lan) "0.0.0.0" else "127.0.0.1"}:$port")
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    fun noteFile(f: File) { if (active != null) { lastFile = f; doneAt = System.currentTimeMillis() } }

    /** 阶段总线：生成链路各点调用，SSE 轮询循环里阶段变化才推事件（脚本浮窗的进度文案源） */
    fun notePhase(p: String, detail: String = "") { if (active != null) { phase = p; phaseDetail = detail } }
    /** deliver 打包元数据时把 GenStats 的阶段耗时带给接口（complete 事件） */
    fun noteGen(gen: String?) { genInfo = gen }
    fun isApi(): Boolean = active != null

    /** 由 generate() 的 finally 调用 */
    @Synchronized fun finish(ok: Boolean, err: String?) {
        if (active == null) return
        Logs.add("api: job finished (${if (ok) "ok" else "failed: ${err ?: "no picture"}"})")
        lastError = err
        if (!ok && err == null) lastError = "generation failed"
        active = null
        latch?.countDown()
    }

    private fun handle(ctx: Context, sock: Socket) {
        sock.use { s ->
            s.soTimeout = 10 * 60 * 1000
            val input = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val path = target.substringBefore('?')
            val rawQuery = target.substringAfter('?', "")
            val query = if (rawQuery.isNotEmpty()) parseQuery(rawQuery) else emptyMap()
            var contentLength = 0
            while (true) {
                val h = readLine(input) ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val body = if (contentLength > 0) readN(input, contentLength) else ByteArray(0)
            when {
                method == "GET" && (path == "/" || path == "/health" || path == "/status") -> sendJson(out, statusJson())
                method == "GET" && path == "/props" -> sendJson(out, propsJson())
                method == "GET" && path == "/models" -> sendJson(out, modelsJson(ctx))
                method == "GET" && path == "/loras" -> sendJson(out, lorasJson(ctx, query["model"]))
                method == "OPTIONS" -> {
                    out.write(
                        ("HTTP/1.1 204 No Content\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Access-Control-Allow-Headers: *\r\n" +
                            "Access-Control-Allow-Methods: GET,POST,OPTIONS\r\n" +
                            "Content-Length: 0\r\n\r\n").toByteArray()
                    )
                    out.flush()
                }
                method == "GET" && path == "/last.png" -> {
                    val f = lastFile
                    if (f != null && f.isFile) {
                        val len = f.length()
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\n" +
                                "Content-Length: $len\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        FileInputStream(f).use { fis -> fis.copyTo(out) }
                        out.flush()
                    } else {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        out.flush()
                    }
                }
                method == "GET" && path == "/bridge.js" -> sendBridgeJs(ctx, out)
                method == "POST" && path == "/lora-trigger" -> sendJson(out, saveLoraTriggerJson(ctx, body))
                method == "POST" && path == "/generate" -> {
                    Logs.add("api: /generate received")
                    generate(ctx, out, body)
                }
                method == "POST" && (path == "/stop" || path == "/cancel") -> {
                    val act = MainActivity.instance
                    if (act != null) {
                        act.stopRequested = true
                        runCatching { Engine.abort(true) }
                        Logs.add("api: $path -> stopRequested=true")
                        sendJson(out, "{\"ok\":true,\"stopped\":true}")
                    } else {
                        sendJson(out, "{\"ok\":false,\"error\":\"app not running\"}")
                    }
                }
                method == "POST" && path == "/prompt" -> comfyPrompt(ctx, out, body)
                method == "GET" && path == "/history" -> sendJson(out, comfyHistoryAll())
                method == "GET" && path.startsWith("/history/") -> sendJson(out, comfyHistoryOne(path.removePrefix("/history/")))
                method == "GET" && path == "/view" -> comfyView(out, rawQuery)
                method == "POST" && path == "/interrupt" -> { comfyInterrupt(body); sendJson(out, "{}") }
                method == "POST" && path == "/queue" -> { comfyQueueDelete(body); sendJson(out, "{}") }
                method == "GET" && path == "/queue" -> sendJson(out, comfyQueueJson())
                method == "GET" && path == "/system_stats" -> sendJson(out, comfySystemStats())
                method == "GET" && path == "/object_info" -> sendJson(out, comfyObjectInfo())
                else -> {
                    out.write(
                        ("HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\n" +
                            "Access-Control-Allow-Origin: *\r\nContent-Length: 22\r\n\r\n" +
                            "{\"error\":\"not found\"}").toByteArray()
                    )
                    out.flush()
                }
            }
        }
    }

    private fun statusJson(): String {
        val act = MainActivity.instance
        return "{\"status\":\"ok\",\"app\":\"Metheus-Qing\",\"version\":\"${BuildConfig.VERSION_NAME}\",\"port\":$port,\"lan\":$lan" +
            ",\"activity\":${act != null},\"busy\":${act?.running == true},\"generating\":${active != null}}"
    }

    private fun propsJson(): String {
        val act = MainActivity.instance ?: return "{\"error\":\"Metheus-Qing is not running\"}"
        val model = act.prefs.getString("model", "") ?: ""
        val st = act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8)
        return "{\"model\":\"$model\",\"steps\":$st,\"width\":${act.sizeW},\"height\":${act.sizeH}}"
    }

    private fun publicModelsRoot(ctx: Context): File? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (!Environment.isExternalStorageManager()) return null
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Metheus"
        )
        val ok = dir.isDirectory || runCatching { dir.mkdirs() }.getOrDefault(false)
        return if (ok && dir.canWrite()) dir else null
    }

    private fun storageRoots(ctx: Context): List<File> =
        listOfNotNull(publicModelsRoot(ctx), ctx.getExternalFilesDir(null))
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

    private fun modelsJson(ctx: Context): String {
        val act = MainActivity.instance
        val current = act?.prefs?.getString("model", "")
            ?: ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE).getString("model", "")
            ?: ""
        val installedNames = linkedSetOf<String>()
        val customNames = linkedSetOf<String>()

        storageRoots(ctx).forEach { filesRoot ->
            filesRoot.listFiles()?.filter { it.isDirectory }?.map { it.name }?.forEach { name ->
                if (!name.startsWith(".") && name !in NON_MODEL_DIRS && !name.endsWith("_bundle")) {
                    installedNames.add(name)
                }
            }
            val customDir = File(filesRoot, "custom")
            if (customDir.isDirectory) {
                customDir.listFiles()
                    ?.filter {
                        !it.name.startsWith(".") && (
                            it.isDirectory ||
                                it.extension.equals("gguf", true) ||
                                it.extension.equals("safetensors", true)
                            )
                    }
                    ?.map { if (it.isDirectory) it.name else it.nameWithoutExtension }
                    ?.filter { it.isNotBlank() }
                    ?.forEach { customNames.add(it) }
            }
        }

        val installed = JSONArray().apply { installedNames.sorted().forEach { put(it) } }
        val customModels = JSONArray().apply { customNames.sorted().forEach { put(it) } }
        return JSONObject().apply {
            put("current", current)
            put("models", installed)
            put("custom_models", customModels)
        }.toString()
    }


    private fun sendBridgeJs(ctx: Context, out: BufferedOutputStream) {
        val f = File(Folders.modelsRoot(ctx), "bridge.js")
        if (!f.isFile) {
            val body = "console.warn('[云山谣桥接] 未找到 /sdcard/Download/Metheus/bridge.js');".toByteArray(Charsets.UTF_8)
            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/javascript; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.UTF_8)
            out.write(hdr); out.write(body); out.flush()
            return
        }
        val body = f.readBytes()
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/javascript; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.UTF_8)
        out.write(hdr); out.write(body); out.flush()
    }

    private fun readLoraTrigger(dir: File): String {
        val f = File(dir, "info.json")
        if (!f.isFile) return ""
        return runCatching {
            val o = JSONObject(f.readText())
            if (o.has("trig")) o.optString("trig") else o.optJSONArray("triggers")?.optString(0).orEmpty()
        }.getOrDefault("").trim()
    }

    private fun saveLoraTriggerJson(ctx: Context, body: ByteArray): String {
        return runCatching {
            val j = JSONObject(String(body, Charsets.UTF_8))
            val name = j.optString("name").trim()
            val trigger = j.optString("trigger").trim()
            val act = MainActivity.instance
            val model = j.optString("model").trim().takeIf { it.isNotEmpty() }
                ?: act?.prefs?.getString("model", "")
                ?: ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE).getString("model", "")
                ?: ""
            if (name.isEmpty() || model.isEmpty()) {
                return JSONObject().put("ok", false).put("error", "missing name or model").toString()
            }
            val targetDir = storageRoots(ctx)
                .map { File(it, "lora/$model/$name") }
                .firstOrNull { it.isDirectory }
                ?: return JSONObject().put("ok", false).put("error", "lora dir not found").toString()
            val infoFile = File(targetDir, "info.json")
            val o = if (infoFile.isFile) runCatching { JSONObject(infoFile.readText()) }.getOrElse { JSONObject() } else JSONObject()
            o.put("trig", trigger)
            infoFile.writeText(o.toString())
            JSONObject().put("ok", true).put("name", name).put("model", model).put("trigger", trigger).toString()
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", e.message ?: "save failed").toString()
        }
    }

    private fun lorasJson(ctx: Context, requestedModel: String?): String {
        val act = MainActivity.instance
        val model = requestedModel?.trim()?.takeIf { it.isNotEmpty() }
            ?: act?.prefs?.getString("model", "")
            ?: ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE).getString("model", "")
            ?: ""
        val loraMap = linkedMapOf<String, Boolean>()
        val trigMap = linkedMapOf<String, String>()
        if (model.isNotBlank()) {
            storageRoots(ctx).forEach { filesRoot ->
                val loraDir = File(filesRoot, "lora/$model")
                if (loraDir.isDirectory) {
                    loraDir.listFiles()?.forEach { f ->
                        if (f.name.startsWith(".")) return@forEach
                        val name = if (f.isDirectory) f.name else f.nameWithoutExtension
                        if (name.isNotBlank()) {
                            val prev = loraMap[name]
                            loraMap[name] = (prev == true) || f.isDirectory
                            if (f.isDirectory && trigMap[name].isNullOrEmpty()) {
                                val t = readLoraTrigger(f)
                                if (t.isNotEmpty()) trigMap[name] = t
                            }
                        }
                    }
                }
            }
        }
        val arr = JSONArray()
        loraMap.entries.sortedBy { it.key.lowercase() }.forEach { (name, isDir) ->
            arr.put(
                JSONObject()
                    .put("name", name)
                    .put("is_dir", isDir)
                    .put("trigger", trigMap[name] ?: "")
            )
        }
        return JSONObject().apply {
            put("model", model)
            put("loras", arr)
        }.toString()
    }

    /** 系统回收了后台 Activity：拉回来再用（有悬浮窗权限时后台启动不受限）；拉不起来返回 null */
    private fun ensureActivity(ctx: Context): MainActivity? {
        var act = MainActivity.instance
        if (act != null) return act
        Logs.add("api: no UI instance — relaunching the activity (system recycled it)")
        runCatching {
            val i = Intent(ctx, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val p = ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE)
            val l = p.getInt("win_l", 0); val t = p.getInt("win_t", 0); val r = p.getInt("win_r", 0); val b = p.getInt("win_b", 0)
            if (r > l && b > t) {   // 之前在小窗里：按原 bounds 拉起，不再全屏弹出
                if (android.os.Build.VERSION.SDK_INT >= 24) {
                    val opts = android.app.ActivityOptions.makeBasic().setLaunchBounds(android.graphics.Rect(l, t, r, b))
                    ctx.startActivity(i, opts.toBundle())
                } else ctx.startActivity(i)
            } else ctx.startActivity(i)
        }.onFailure { Logs.add("api: relaunch failed: ${it.message}") }
        val t0 = System.currentTimeMillis()
        while (MainActivity.instance == null && System.currentTimeMillis() - t0 < 6000) Thread.sleep(100)
        act = MainActivity.instance
        if (act != null) Logs.add("api: UI instance back in ${System.currentTimeMillis() - t0} ms")
        else Logs.add("api: relaunch did not produce a UI instance in 6 s — refusing")
        return act
    }

    /** 认领唯一的一把生成锁：/generate 与 ComfyUI 队列共用，避免两边同时起任务 */
    @Synchronized private fun claim(act: MainActivity, job: MainActivity.Job): Boolean {
        if (act.running || active != null) return false
        active = job; lastFile = null; lastError = null; doneAt = 0; genInfo = null; phase = "queued"; phaseDetail = ""
        latch = CountDownLatch(1)
        return true
    }

    private fun generate(ctx: Context, out: BufferedOutputStream, body: ByteArray) {
        val act = ensureActivity(ctx)
        if (act == null) {
            sseError(out, "Metheus-Qing is not running and could not start itself. Open the app once (and allow Display-over-other-apps in its settings).")
            return
        }
        if (act.running || active != null) { Logs.add("api: rejected busy (running=${act.running}, api=${active != null})"); sseError(out, "busy: another generation is running"); return }
        val job = try { buildJob(act, JSONObject(String(body, Charsets.UTF_8))) }
        catch (e: Exception) { Logs.add("api: bad request: ${e.message}"); sseError(out, "bad request: ${e.message}"); return }
        if (job.prompt.isBlank()) { Logs.add("api: rejected empty prompt"); sseError(out, "empty prompt"); return }
        if (!claim(act, job)) { Logs.add("api: rejected busy (claimed meanwhile)"); sseError(out, "busy: another generation is running"); return }
        val t0 = System.currentTimeMillis()
        writeHead(out, "text/event-stream; charset=utf-8")
        bridgeEtaMs = null
        sse(out, """{"type":"progress","step":0,"total_steps":${job.steps},"percent":0,"elapsed_ms":0,"eta_ms":null}""")
        out.flush()
        act.runOnUiThread {
            runCatching { act.generate(listOf(job)) }
                .onFailure { e ->
                    Logs.add("api: ui generate threw: ${e.message}")
                    finish(false, e.message ?: "ui generate failed")
                }
        }
        Logs.add("api: job started (model=${job.model}, ${job.w}×${job.h}, ${job.steps} steps, loras=${job.loras.size})")

        val deadline = System.currentTimeMillis() + 30 * 60 * 1000L
        var lastPhase = ""; var lastDetail = ""
        while (System.currentTimeMillis() < deadline) {
            if (latch?.await(500, TimeUnit.MILLISECONDS) == true) break
            val ph = phase; val pd = phaseDetail
            // 阶段或细节变化都推：编码是同一 phase 下 detail=d/n 递增，只盯 phase 会一条都发不出去
            if (ph != lastPhase || pd != lastDetail) { lastPhase = ph; lastDetail = pd
                runCatching { sse(out, "{\"type\":\"phase\",\"phase\":\"$ph\",\"detail\":\"$pd\"}"); out.flush() } }
            val total = act.stepsNow.coerceAtLeast(job.steps)
            val step = act.stepNow.coerceAtLeast(0)
            val pct = if (total > 0) (step * 100 / total).coerceIn(0, 99) else 0
            runCatching {
                val elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                val etaJson = bridgeEtaMs?.toString() ?: "null"
                sse(out, """{"type":"progress","step":$step,"total_steps":$total,"percent":$pct,"elapsed_ms":$elapsedMs,"eta_ms":$etaJson,"phase":"$ph","detail":"$pd"}""")
                out.flush()
            }
        }
        bridgeEtaMs = null
        if (latch?.count == 1L) {
            Logs.add("api: generation timed out")
            runCatching { sse(out, """{"type":"error","message":"timeout after 30 minutes"}"""); out.flush() }
            synchronized(this) { active = null }
            return
        }
        val f = lastFile
        if (f != null && f.isFile) {
            val jpeg = job.format == "jpeg"
            try {
                val bmp = android.graphics.BitmapFactory.decodeFile(f.path)
                if (bmp != null) {
                    val bw: Int
                    val bh: Int
                    val b64: String
                    try {
                        bw = bmp.width
                        bh = bmp.height
                        b64 = if (jpeg) {
                            val bo = java.io.ByteArrayOutputStream()
                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, bo)
                            Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
                        } else {
                            val px = IntArray(bw * bh)
                            bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
                            val rgb = ByteArray(bw * bh * 3)
                            var o = 0
                            for (c in px) {
                                rgb[o++] = (c shr 16).toByte()
                                rgb[o++] = (c shr 8).toByte()
                                rgb[o++] = c.toByte()
                            }
                            Base64.encodeToString(rgb, Base64.NO_WRAP)
                        }
                    } finally {
                        bmp.recycle()
                    }
                    val imgFmt = if (jpeg) ",\"img\":\"jpeg\"" else ""
                    val tGen = if (doneAt > 0) doneAt - t0 else System.currentTimeMillis() - t0
                    val stages = genInfo?.let { g -> runCatching { JSONObject(g) }.getOrNull() }?.let { g ->
                        buildString {
                            g.optDouble("seconds", -1.0).takeIf { it >= 0 }?.let { append(",\"app_seconds\":$it") }
                            g.optDouble("text_encoder_s", -1.0).takeIf { it >= 0 }?.let { append(",\"text_encoder_s\":$it") }
                            g.optDouble("refiner_s", -1.0).takeIf { it >= 0 }?.let { append(",\"refiner_s\":$it") }
                            g.optDouble("dit_s", -1.0).takeIf { it >= 0 }?.let { append(",\"dit_s\":$it") }
                            g.optDouble("vae_s", -1.0).takeIf { it >= 0 }?.let { append(",\"vae_s\":$it") }
                            g.optInt("prompt_tokens", 0).takeIf { it > 0 }?.let { append(",\"prompt_tokens\":$it") }
                        }
                    } ?: ""
                    sse(out, """{"type":"complete","image":"$b64","width":$bw,"height":$bh,"seed":${job.seed ?: 0},"generation_time_ms":$tGen$imgFmt$stages}""")
                } else {
                    sse(out, """{"type":"error","message":"could not decode the picture"}""")
                }
            } catch (e: OutOfMemoryError) {
                Logs.add("api: OOM encoding result image: ${e.message}")
                sse(out, """{"type":"error","message":"out of memory encoding image"}""")
            }
        } else {
            sse(out, """{"type":"error","message":"${(lastError ?: "no picture").replace("\"", "'")}"}""")
        }
        runCatching { out.flush() }
    }

    private fun negOf(req: JSONObject): String? = when {
        req.has("negative_prompt") && !req.isNull("negative_prompt") -> req.optString("negative_prompt", "")
        req.has("negative") && !req.isNull("negative") -> req.optString("negative", "")
        else -> null
    }

    /** 端口只接收提示词的两个开关：(正面, 负面)；负面只有正面开着才算；旧键 api_prompt_only=true 视作两个都开 */
    private fun promptFlags(act: MainActivity): Pair<Boolean, Boolean> {
        val p = act.prefs
        if (p.contains("api_prompt_pos_only")) {
            val pos = p.getBoolean("api_prompt_pos_only", false)
            return pos to (pos && p.getBoolean("api_prompt_neg_only", false))
        }
        val legacy = p.getBoolean("api_prompt_only", false)
        return legacy to legacy
    }

    /** 只收提示词：端口只读正/负提示词（负向由调用方按开关决定给不给），其余一律用 App 内当前设置（防止脚本参数把出图搞坏） */
    private fun promptOnlyJob(act: MainActivity, rawPrompt: String, negative: String?, format: String): MainActivity.Job {
        val model = (act.prefs.getString("model", "") ?: "").ifEmpty { "krea" }
        val steps = act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8)
        val sz = if (act.sizeW > 0 && act.sizeH > 0) act.sizeW to act.sizeH else act.sizeOf(model, act.prefs.getInt("ratio", 0))
        var w = sz.first; var h = sz.second
        act.promptRatioSize(model, rawPrompt, null)?.let { p -> w = p.first; h = p.second }
        val seed = act.prefs.getString("seed_box", "")?.trim()?.toLongOrNull()
        return MainActivity.Job(act.expandPromptFor(model, rawPrompt), steps, seed, w, h, model, act.loraList(model),
            raw = rawPrompt, format = format, negative = negative, cfg = null)
    }

    /** 请求里的字段优先；没给 / 0 就用 App 当前设置（只给 prompt 就是极简）；端口只接收提示词（正面/负面开关）时只读提示词 */
    private fun buildJob(act: MainActivity, req: JSONObject): MainActivity.Job {
        val rawPrompt = req.optString("prompt", "")
        val format = req.optString("format", "rgb").trim().lowercase()
        val neg = negOf(req)
        val (posOnly, negOnly) = promptFlags(act)
        if (posOnly) return promptOnlyJob(act, rawPrompt, if (negOnly) neg else null, format)
        val customModel = req.optString("custom_model", "").trim()
        val model = req.optString("model", "").ifEmpty { act.prefs.getString("model", "") ?: "krea" }
        val steps = req.optInt("steps", 0).takeIf { it > 0 } ?: act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8)
        val w0 = req.optInt("width", 0)
        val h0 = req.optInt("height", 0)
        val size = req.optInt("size", 0)
        // 提示词比例识别开着、提示词（原文）里有白名单比例时：它 > 接口的 aspect_ratio > 原有比例设置
        val promptSize = act.apiPromptRatio(model, rawPrompt, req)
        val (dw, dh) = when {
            promptSize != null -> promptSize
            size > 0 -> size to size
            w0 > 0 && h0 > 0 -> w0 to h0
            else -> {
                val ar = req.optString("aspect_ratio", "").trim()
                if (ar.isNotEmpty()) aspectSize(act, model, ar)
                else if (act.sizeW > 0 && act.sizeH > 0) act.sizeW to act.sizeH
                else act.sizeOf(model, act.prefs.getInt("ratio", 0))
            }
        }
        val w = if (w0 > 0) w0 else dw
        val h = if (h0 > 0) h0 else dh
        val seed = if (req.has("seed") && !req.isNull("seed")) req.optLong("seed") else null

        // 显式传 loras: [] 时返回空列表，绝不回退到 act.loraList(model)
        val loras: List<Pair<String, Int>> = if (req.has("loras") && !req.isNull("loras")) {
            val reqLoras = req.optJSONArray("loras")
            if (reqLoras == null) emptyList()
            else (0 until reqLoras.length()).mapNotNull { i ->
                when (val o = reqLoras.opt(i)) {
                    is String -> o.takeIf { it.isNotBlank() }?.let { it to 100 }
                    is JSONObject -> o.optString("name", "").takeIf { it.isNotEmpty() }?.let {
                        val pct = when {
                            o.has("pct") && !o.isNull("pct") -> o.optInt("pct", 100)
                            o.has("weight") && !o.isNull("weight") -> Math.round(o.optDouble("weight", 1.0) * 100.0).toInt()
                            else -> 100
                        }
                        it to pct
                    }
                    else -> null
                }
            }
        } else {
            act.loraList(model)
        }

        val reqSampler = req.optString("sampler", "").trim().takeIf { it.isNotEmpty() }
        val reqSched = req.optString("scheduler", "").trim().takeIf { it.isNotEmpty() }
        if (req.has("custom_model")) {
            val kind = Advanced.kindOf(model)
            runCatching { Advanced.setCustom(kind, customModel) }
                .onSuccess { Logs.add("api: setCustom($kind, '$customModel')") }
                .onFailure { Logs.add("api: setCustom failed: ${it.message}") }
        }
        // 负向词 / CFG（可选；别名 negative_prompt / negative）：只对这一张生效
        val cfgIn = req.optDouble("cfg", Double.NaN)
        val cfg = if (cfgIn.isFinite() && cfgIn > 0) cfgIn.toFloat() else null
        // 关键词自动展开与界面共用同一套函数（对当前模型系列的全部模板生效）；不设长度上限
        val expanded = act.expandPromptFor(model, rawPrompt)
        return MainActivity.Job(expanded, steps, seed, w, h, model, loras, raw = rawPrompt,
            format = format, sampler = reqSampler, scheduler = reqSched, negative = neg, cfg = cfg, explicitLoras = req.has("loras") && !req.isNull("loras"))
    }

    private fun aspectSize(act: MainActivity, model: String, ar: String): Pair<Int, Int> {
        val norm = ar.replace("：", ":").replace("×", ":").replace("*", ":").replace("x", ":")
        val idx = act.RATIOS.indexOfFirst { it.first == norm }
        if (idx >= 0) return act.sizeOf(model, idx)
        val m = Regex("^(\\d+)\\s*:\\s*(\\d+)$").find(norm) ?: return act.sizeOf(model, act.prefs.getInt("ratio", 0))
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        if (a <= 0 || b <= 0) return act.sizeOf(model, act.prefs.getInt("ratio", 0))
        fun r16(v: Double) = (Math.round(v / 16.0) * 16).toInt().coerceAtLeast(256)
        return if (a >= b) 1344 to r16(1344.0 * b / a) else r16(1344.0 * a / b) to 1344
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()

    // ───────────────────────── ComfyUI 简单工作流（/prompt /history /view /interrupt /queue /system_stats /object_info） ─────────────────────────
    // 只解析 API-format 的 txt2img 简单图（CheckpointLoaderSimple → CLIPTextEncode×2 → EmptyLatentImage → KSampler → VAEDecode → SaveImage）；
    // 不执行节点图，遇到其它节点类型直接回复 ComfyUI 风格的 node_errors；接口端口跟随设置的 api_port。

    private fun comfyPrompt(ctx: Context, out: BufferedOutputStream, body: ByteArray) {
        val act = ensureActivity(ctx)
        if (act == null) { sendJson(out, JSONObject().put("error", JSONObject().put("message", "Metheus-Qing is not running")).toString(), 503); return }
        val root = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        if (root == null) { sendJson(out, comfyErrJson(JSONObject(), "bad json"), 400); return }
        val graph = root.optJSONObject("prompt")
        if (graph == null) { sendJson(out, comfyErrJson(JSONObject(), "missing prompt graph"), 400); return }
        val spec = try { parseWorkflow(act, graph) }
        catch (e: ComfyFail) { Logs.add("api: comfy bad workflow: ${e.message}"); sendJson(out, comfyErrJson(e.nodeErrors, e.message ?: "bad workflow"), 400); return }
        catch (e: Exception) { Logs.add("api: comfy bad workflow: ${e.message}"); sendJson(out, comfyErrJson(JSONObject(), "bad workflow: ${e.message}"), 400); return }
        if (spec.job.prompt.isBlank()) { sendJson(out, comfyErrJson(JSONObject(), "empty prompt"), 400); return }
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(32)
        var number = 0
        synchronized(comfyLock) {
            if (comfyPending.size >= 32) { sendJson(out, comfyErrJson(JSONObject(), "queue full"), 400); return }
            number = ++comfyNumber
            comfyPending.addLast(ComfyJob(id, spec.nodeId, spec.prefix, spec.job, graph, number))
        }
        ensureComfyWorker()
        Logs.add("api: comfy /prompt queued $id (${spec.job.model}, ${spec.job.w}x${spec.job.h}, ${spec.job.steps} steps, negative ${spec.job.negative?.length ?: -1} chars, cfg ${spec.job.cfg})")
        sendJson(out, JSONObject().put("prompt_id", id).put("number", number).put("node_errors", JSONObject()).toString())
    }

    private fun comfyErrJson(nodeErrors: JSONObject, message: String): String =
        JSONObject().put("error", JSONObject().put("type", "prompt_outputs_failed_validation").put("message", message).put("details", message))
            .put("node_errors", nodeErrors).toString()

    /** 沿输出节点 → VAEDecode → KSampler → (CLIPTextEncode×2 / EmptyLatentImage / 模型加载节点) 反向收集参数 */
    private fun parseWorkflow(act: MainActivity, graph: JSONObject): ComfySpec {
        val errs = JSONObject()
        fun cls(id: String): String = graph.optJSONObject(id)?.optString("class_type", "") ?: ""
        fun inputs(id: String): JSONObject? = graph.optJSONObject(id)?.optJSONObject("inputs")
        fun link(v: Any?): String? = (v as? JSONArray)?.takeIf { it.length() >= 1 }?.optString(0, "")?.trim()?.takeIf { it.isNotEmpty() }
        fun nodeErr(id: String, type: String, msg: String) {
            errs.put(id, JSONObject()
                .put("errors", JSONArray().put(JSONObject().put("type", type).put("message", msg).put("details", msg).put("extra_info", JSONObject())))
                .put("class_type", cls(id)).put("dependent_outputs", JSONArray()))
        }
        fun fail(id: String, type: String, msg: String): Nothing { nodeErr(id, type, msg); throw ComfyFail(errs, msg) }

        // 输出节点：SaveImage 优先；没有就接受 PreviewImage（LittleWhiteBox 的默认工作流）
        val saves = ArrayList<String>(); val previews = ArrayList<String>()
        graph.keys().forEach { when (cls(it)) { "SaveImage" -> saves.add(it); "PreviewImage" -> previews.add(it) } }
        val outs = if (saves.isNotEmpty()) saves else previews
        if (outs.isEmpty()) {
            errs.put("_output", JSONObject().put("errors", JSONArray().put(JSONObject().put("type", "no_output").put("message", "simple workflow needs a SaveImage (or PreviewImage) node"))))
            throw ComfyFail(errs, "no output node")
        }
        if (outs.size > 1) outs.drop(1).forEach { fail(it, "unsupported_node", "only one SaveImage/PreviewImage is supported") }
        val saveId = outs[0]
        val saveIn = inputs(saveId) ?: JSONObject()
        val prefix = saveIn.optString("filename_prefix", "Kroma")
        val decId = link(saveIn.opt("images")) ?: fail(saveId, "missing_input", "images is not linked")
        if (cls(decId) != "VAEDecode") fail(decId, "unsupported_node", "expected VAEDecode, got ${cls(decId)}")
        val decIn = inputs(decId) ?: JSONObject()
        val ksId = link(decIn.opt("samples")) ?: fail(decId, "missing_input", "VAEDecode.samples is not linked")
        if (cls(ksId) != "KSampler") fail(ksId, "unsupported_node", "expected KSampler (simple workflow), got ${cls(ksId)}")
        val ks = inputs(ksId) ?: JSONObject()

        // 正向/负向：可经 FluxGuidance 包装再进 CLIPTextEncode（BaiBai 的 Flux 简易模板）
        fun textEnd(id0: String): String {
            var id = id0; var guard = 0
            while (guard++ < 16) {
                val c = cls(id)
                if (c == "CLIPTextEncode") return inputs(id)?.optString("text", "") ?: ""
                if (c == "FluxGuidance") { id = link(inputs(id)?.opt("conditioning")) ?: fail(id, "missing_input", "FluxGuidance.conditioning is not linked"); continue }
                fail(id, "unsupported_node", "expected CLIPTextEncode, got $c")
            }
            fail(id0, "unsupported_node", "conditioning chain too deep")
        }
        val posId = link(ks.opt("positive")) ?: fail(ksId, "missing_input", "KSampler.positive is not linked")
        val negId = link(ks.opt("negative"))
        val positive = textEnd(posId)
        val negative = if (negId != null) textEnd(negId) else ""

        // 只收提示词模式：两段文本到手就够了，其余字段（模型/尺寸/步数/denoise…）全部忽略，用 App 内设置
        val (posOnly, negOnly) = promptFlags(act)
        if (posOnly) return ComfySpec(promptOnlyJob(act, positive, if (negOnly) negative.ifEmpty { null } else null, "rgb"), saveId, prefix)

        val latId = link(ks.opt("latent_image")) ?: fail(ksId, "missing_input", "KSampler.latent_image is not linked")
        val latCls = cls(latId)
        if (latCls !in setOf("EmptyLatentImage", "EmptySD3LatentImage", "EmptyFlux2LatentImage")) fail(latId, "unsupported_node", "expected an Empty*LatentImage node, got $latCls")

        // 模型链：KSampler.model → ModelSamplingAuraFlow / LoraLoader(ModelOnly) → CheckpointLoaderSimple / UNETLoader / UnetLoaderGGUF
        var cur = link(ks.opt("model")) ?: fail(ksId, "missing_input", "KSampler.model is not linked")
        val wfLoras = ArrayList<Pair<String, Double>>()
        var modelKey = ""
        var found = false
        var guard = 0
        while (guard++ < 32) {
            val c = cls(cur)
            val ci = inputs(cur) ?: JSONObject()
            when (c) {
                "CheckpointLoaderSimple" -> { modelKey = ci.optString("ckpt_name", ""); found = true; break }
                "UNETLoader", "UnetLoaderGGUF" -> { modelKey = ci.optString("unet_name", ""); found = true; break }
                "LoraLoaderModelOnly", "LoraLoader" -> {
                    val ln = ci.optString("lora_name", "").trim()
                    if (ln.isNotEmpty()) wfLoras.add(ln to ci.optDouble("strength_model", 1.0))
                    cur = link(ci.opt("model")) ?: fail(cur, "missing_input", "$c.model is not linked")
                }
                "ModelSamplingAuraFlow" -> cur = link(ci.opt("model")) ?: fail(cur, "missing_input", "ModelSamplingAuraFlow.model is not linked")
                else -> fail(cur, "unsupported_node", "expected a model loader, got $c")
            }
        }
        if (!found) fail(cur, "unsupported_node", "model chain too deep")

        val latIn = inputs(latId) ?: JSONObject()
        val batch = latIn.optInt("batch_size", 1)
        if (batch != 1) fail(latId, "unsupported_batch", "batch_size must be 1 (got $batch)")
        val denoise = ks.optDouble("denoise", 1.0)
        if (!denoise.isFinite() || denoise < 0.999) fail(ksId, "unsupported_denoise", "img2img (denoise < 1) is not supported: $denoise")

        val currentModel = (act.prefs.getString("model", "") ?: "").ifEmpty { "krea" }
        val model = comfyModel(modelKey, currentModel)
        val steps = ks.optInt("steps", 0).takeIf { it > 0 } ?: (act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8))
        val seed = if (ks.has("seed")) ks.optLong("seed", 0L) else null
        var w = latIn.optInt("width", 0); var h = latIn.optInt("height", 0)
        if (w <= 0 || h <= 0) {
            val sz = if (act.sizeW > 0 && act.sizeH > 0) act.sizeW to act.sizeH else act.sizeOf(model, act.prefs.getInt("ratio", 0))
            w = sz.first; h = sz.second
        }
        act.promptRatioSize(model, positive, null)?.let { p -> w = p.first; h = p.second }
        val cfgIn = ks.optDouble("cfg", 0.0)
        val cfg = if (cfgIn.isFinite() && cfgIn > 0) cfgIn.toFloat() else null
        val sampler = comfySampler(ks.optString("sampler_name", ""))
        val sched = comfySched(ks.optString("scheduler", ""))
        // 工作流里的 LoRA（简易模板的 LoraLoaderModelOnly/LoraLoader）：名字命中 App 该模型的 LoRA 目录就挂上；
        // 一个都没命中（或本来就没写）就用 App 当前挂载
        val mapped = wfLoras.mapNotNull { (raw, st) ->
            val name = raw.removeSuffix(".safetensors").removeSuffix(".sft")
            if (File(act.models.root, "lora/$model/$name").isDirectory) name to (st * 100).toInt().coerceIn(0, 200) else null
        }
        val loras = if (mapped.isEmpty()) act.loraList(model) else mapped
        return ComfySpec(MainActivity.Job(act.expandPromptFor(model, positive), steps, seed, w, h, model, loras, raw = positive,
            format = "rgb", sampler = sampler, scheduler = sched, negative = negative, cfg = cfg, explicitLoras = mapped.isNotEmpty()), saveId, prefix)
    }

    private fun comfyModel(ckpt: String, current: String): String {
        val s = ckpt.lowercase()
        return when {
            s.contains("sdxl") -> "sdxl"
            s.contains("klein9") || (s.contains("klein") && (s.contains("9b") || s.contains("9 b"))) -> "klein9"
            s.contains("klein") -> "klein"
            s.contains("moss") -> "moss"
            s.contains("anima") -> "anima"
            s.contains("krea") -> "krea"
            s.contains("zimage") || s.contains("z-image") || s.contains("z_image") -> "zimage"
            else -> current
        }
    }

    private fun comfySampler(n: String): String? = when (n.trim().lowercase()) {
        "er_sde" -> "er_sde"
        "euler" -> "euler"; "euler_ancestral" -> "euler_ancestral"
        "dpmpp_2m" -> "dpmpp_2m"; "dpmpp_2m_sde" -> "dpmpp_2m_sde"
        "res_multistep" -> "res_multistep"; "uni_pc" -> "uni_pc"
        "lcm" -> "euler"
        else -> null
    }

    private fun comfySched(n: String): String? {
        val v = n.trim().lowercase()
        return if (v in setOf("simple", "karras", "linear", "exponential", "normal", "sgm_uniform", "beta")) v else null
    }

    private fun ensureComfyWorker() {
        if (comfyWorker?.isAlive == true) return
        synchronized(comfyLock) {
            if (comfyWorker?.isAlive == true) return
            comfyWorker = Thread {
                while (true) {
                    try {
                        val act = MainActivity.instance
                        if (act != null && !act.running && active == null) {
                            val cj = synchronized(comfyLock) { comfyPending.peekFirst() }
                            if (cj != null && claim(act, cj.job)) {
                                val l = latch
                                synchronized(comfyLock) { comfyPending.removeFirst(); comfyRunning = cj }
                                runComfy(act, cj, l)
                                synchronized(comfyLock) { comfyRunning = null }
                                continue
                            }
                        }
                        Thread.sleep(120)
                    } catch (_: InterruptedException) { return@Thread }
                    catch (e: Throwable) { Logs.add("api: comfy worker: ${e.message}"); runCatching { Thread.sleep(300) } }
                }
            }.apply { isDaemon = true; name = "comfy-worker"; start() }
        }
    }

    private fun runComfy(act: MainActivity, cj: ComfyJob, l: CountDownLatch?) {
        Logs.add("api: comfy running ${cj.id} (${cj.job.model} ${cj.job.w}x${cj.job.h} ${cj.job.steps} steps)")
        try { act.runOnUiThread { act.generate(listOf(cj.job)) } }
        catch (e: Throwable) { markComfy(cj, null, "could not start: ${e.message}"); return }
        val ok = l?.await(30, TimeUnit.MINUTES) ?: false
        val f = if (ok) lastFile else null
        val err = lastError
        markComfy(cj, f, if (ok) null else (err ?: "generation failed or timed out"))
    }

    private fun markComfy(cj: ComfyJob, f: File?, err: String?) {
        val done = f != null && f.isFile
        val outputs = JSONObject()
        if (done) {
            val file = f!!
            outputs.put(cj.nodeId, JSONObject().put("images", JSONArray().put(JSONObject().put("filename", file.name).put("subfolder", "").put("type", "output"))))
            synchronized(comfyLock) { comfyFiles[file.name] = file; while (comfyFiles.size > 64) comfyFiles.remove(comfyFiles.keys.first()) }
        }
        val messages = JSONArray()
        if (done) messages.put(JSONArray().put("execution_success").put(JSONObject().put("prompt_id", cj.id)))
        else messages.put(JSONArray().put("execution_error").put(JSONObject().put("prompt_id", cj.id).put("exception_message", err ?: "generation failed")))
        val entry = JSONObject()
            .put("prompt", JSONArray().put(cj.number).put(cj.id).put(JSONObject()).put(JSONObject()).put(JSONArray()))
            .put("outputs", outputs)
            .put("status", JSONObject().put("status_str", if (done) "success" else "error").put("completed", true).put("messages", messages))
        synchronized(comfyLock) {
            comfyHistory[cj.id] = entry
            while (comfyHistory.size > 64) comfyHistory.remove(comfyHistory.keys.first())
        }
        Logs.add("api: comfy ${cj.id} ${if (done) "ok -> ${f?.name}" else "failed: ${err ?: "no picture"}"}")
    }

    private fun comfyInterrupt(body: ByteArray) {
        val root = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val pid = root?.optString("prompt_id", "")?.trim() ?: ""
        // 带 prompt_id 时只中断那一个（新版 ComfyUI / BaiBai 的行为）；不带就是原来的「停当前」
        if (pid.isNotEmpty()) {
            val runningComfy = synchronized(comfyLock) { comfyRunning }
            if (runningComfy == null || runningComfy.id != pid) return
        }
        val act = MainActivity.instance
        if (act != null && act.running) {
            Logs.add("api: /interrupt — stop requested")
            act.stopRequested = true
            act.runOnUiThread { runCatching { Engine.abort(true) } }
        }
        val dropped = ArrayList<ComfyJob>()
        synchronized(comfyLock) { while (comfyPending.isNotEmpty()) dropped.add(comfyPending.removeFirst()) }
        for (cj in dropped) markComfy(cj, null, "interrupted")
    }

    /** POST /queue {delete:[id,…]}：把还在排队的任务摘掉（正在跑的那个不在此列，由 /interrupt 管） */
    private fun comfyQueueDelete(body: ByteArray) {
        val root = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return
        val del = root.optJSONArray("delete") ?: return
        val ids = (0 until del.length()).mapNotNull { del.optString(it, "").takeIf { s -> s.isNotEmpty() } }.toSet()
        if (ids.isEmpty()) return
        val kept = ArrayList<ComfyJob>()
        synchronized(comfyLock) {
            while (comfyPending.isNotEmpty()) { val j = comfyPending.removeFirst(); if (j.id !in ids) kept.add(j) }
            kept.forEach { comfyPending.addLast(it) }
        }
        Logs.add("api: comfy queue delete ${ids.joinToString(",")}")
    }

    private fun comfyHistoryOne(id: String): String {
        val e = synchronized(comfyLock) { comfyHistory[id] } ?: return "{}"
        return JSONObject().put(id, e).toString()
    }

    private fun comfyHistoryAll(): String {
        val o = JSONObject()
        synchronized(comfyLock) { for ((k, v) in comfyHistory) o.put(k, v) }
        return o.toString()
    }

    private fun comfyView(out: BufferedOutputStream, query: String) {
        val q = HashMap<String, String>()
        query.split('&').forEach { p ->
            if (p.isNotEmpty()) {
                val k = p.substringBefore('='); val v = p.substringAfter('=', "")
                q[runCatching { java.net.URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)] =
                    runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            }
        }
        val fn = q["filename"]
        val f = fn?.let { synchronized(comfyLock) { comfyFiles[it] } }
        if (fn == null || f == null || !f.isFile) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); out.flush(); return
        }
        val b = f.readBytes()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(b); out.flush()
    }

    private fun comfyQueueJson(): String {
        val run = JSONArray(); val pend = JSONArray()
        fun item(cj: ComfyJob) = JSONArray().put(cj.number).put(cj.id).put(JSONObject()).put(JSONObject()).put(JSONArray())
        synchronized(comfyLock) {
            comfyRunning?.let { run.put(item(it)) }
            for (cj in comfyPending) pend.put(item(cj))
        }
        return JSONObject().put("queue_running", run).put("queue_pending", pend).toString()
    }

    private fun comfySystemStats(): String {
        val sys = JSONObject().put("os", "android").put("comfyui_version", "Metheus-Qing-${BuildConfig.VERSION_NAME}")
            .put("python_version", "-").put("pytorch_version", "-").put("embedded_python", false).put("argv", JSONArray())
        val dev = JSONObject().put("name", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()).put("type", "cpu")
            .put("index", 0).put("vram_total", 0).put("vram_free", 0).put("torch_vram_total", 0).put("torch_vram_free", 0)
        return JSONObject().put("system", sys).put("devices", JSONArray().put(dev)).toString()
    }

    private fun comfyObjectInfo(): String {
        fun options(vals: List<String>): JSONArray = JSONArray().put(JSONArray(vals))
        fun intSpec(d: Int, mn: Int, mx: Int, step: Int): JSONArray = JSONArray().put("INT").put(JSONObject().put("default", d).put("min", mn).put("max", mx).put("step", step))
        fun floatSpec(d: Double, mn: Double, mx: Double): JSONArray = JSONArray().put("FLOAT").put(JSONObject().put("default", d).put("min", mn).put("max", mx))
        fun node(name: String, cat: String, out: List<String>, req: JSONObject, outputNode: Boolean = false): JSONObject =
            JSONObject().put("input", JSONObject().put("required", req).put("optional", JSONObject()))
                .put("output", JSONArray(out)).put("output_name", JSONArray(out))
                .put("name", name).put("display_name", name).put("description", "").put("category", cat)
                .put("output_node", outputNode).put("python_module", "nodes")

        // 真实可列的东西：本机可画图的模型、已装的 LoRA（供 BaiBai 等插件的 ComfyUI 简单模式下拉用）
        val act = MainActivity.instance
        val models = act?.let { a -> runCatching { a.graphModels() }.getOrNull() } ?: emptyList()
        val ids = models.ifEmpty { listOf("krea", "anima", "moss", "klein", "klein9", "zimage", "sdxl") }
        val ggufs = ids.map { "$it.gguf" }
        val loras = LinkedHashSet<String>()
        if (act != null) for (m in ids) runCatching { act.loras(m).forEach { loras.add(it.name) } }
        val loraNames = loras.toList().ifEmpty { listOf("kroma-lora.safetensors") }
        // App 没有的文件级 VAE / 文本编码器：给非空占位名让表单过校验；具体值解析工作流时一律忽略（用 App 内置的）
        val vaes = listOf("flux2-vae_small.safetensors")
        val clips = listOf("qwen_3.5_vl.safetensors", "qwen_2.5_vl.safetensors", "t5xxl_fp16.safetensors", "clip_l.safetensors")
        val samplers = listOf("er_sde", "euler", "euler_ancestral", "dpmpp_2m", "dpmpp_2m_sde", "res_multistep", "uni_pc", "lcm")
        val schedulers = listOf("simple", "karras", "linear", "exponential", "normal", "sgm_uniform", "beta")

        val info = JSONObject()
        info.put("CheckpointLoaderSimple", node("CheckpointLoaderSimple", "loaders", listOf("MODEL", "CLIP", "VAE"),
            JSONObject().put("ckpt_name", options(ids))))
        info.put("UNETLoader", node("UNETLoader", "loaders", listOf("MODEL"),
            JSONObject().put("unet_name", options(ids)).put("weight_dtype", options(listOf("default")))))
        info.put("UnetLoaderGGUF", node("UnetLoaderGGUF", "loaders", listOf("MODEL"),
            JSONObject().put("unet_name", options(ggufs))))
        info.put("VAELoader", node("VAELoader", "loaders", listOf("VAE"),
            JSONObject().put("vae_name", options(vaes))))
        info.put("CLIPLoader", node("CLIPLoader", "loaders", listOf("CLIP"),
            JSONObject().put("clip_name", options(clips)).put("type", options(listOf("stable_diffusion", "flux", "qwen_image", "moss_image")))))
        info.put("DualCLIPLoader", node("DualCLIPLoader", "loaders", listOf("CLIP"),
            JSONObject().put("clip_name1", options(clips)).put("clip_name2", options(clips)).put("type", options(listOf("flux")))))
        info.put("LoraLoader", node("LoraLoader", "loaders", listOf("MODEL", "CLIP"),
            JSONObject().put("lora_name", options(loraNames)).put("strength_model", floatSpec(1.0, -10.0, 10.0)).put("strength_clip", floatSpec(1.0, -10.0, 10.0))
                .put("model", JSONArray().put("MODEL")).put("clip", JSONArray().put("CLIP"))))
        info.put("LoraLoaderModelOnly", node("LoraLoaderModelOnly", "loaders", listOf("MODEL"),
            JSONObject().put("lora_name", options(loraNames)).put("strength_model", floatSpec(1.0, -10.0, 10.0)).put("model", JSONArray().put("MODEL"))))
        info.put("CLIPTextEncode", node("CLIPTextEncode", "conditioning", listOf("CONDITIONING"),
            JSONObject().put("text", JSONArray().put("STRING").put(JSONObject().put("multiline", true))).put("clip", JSONArray().put("CLIP"))))
        info.put("FluxGuidance", node("FluxGuidance", "conditioning", listOf("CONDITIONING"),
            JSONObject().put("conditioning", JSONArray().put("CONDITIONING")).put("guidance", floatSpec(3.5, 0.0, 100.0))))
        info.put("ModelSamplingAuraFlow", node("ModelSamplingAuraFlow", "advanced/model", listOf("MODEL"),
            JSONObject().put("model", JSONArray().put("MODEL")).put("shift", floatSpec(3.0, 0.0, 100.0))))
        for (n in listOf("EmptyLatentImage", "EmptySD3LatentImage", "EmptyFlux2LatentImage")) {
            info.put(n, node(n, "latent", listOf("LATENT"),
                JSONObject().put("width", intSpec(1024, 16, 4096, 16)).put("height", intSpec(1024, 16, 4096, 16)).put("batch_size", intSpec(1, 1, 1, 1))))
        }
        info.put("KSampler", node("KSampler", "sampling", listOf("LATENT"),
            JSONObject().put("model", JSONArray().put("MODEL")).put("seed", intSpec(0, 0, 0x7FFFFFFF, 1))
                .put("steps", intSpec(20, 1, 100, 1)).put("cfg", floatSpec(1.0, 0.0, 100.0))
                .put("sampler_name", options(samplers)).put("scheduler", options(schedulers))
                .put("positive", JSONArray().put("CONDITIONING")).put("negative", JSONArray().put("CONDITIONING"))
                .put("latent_image", JSONArray().put("LATENT")).put("denoise", floatSpec(1.0, 0.0, 1.0))))
        info.put("VAEDecode", node("VAEDecode", "latent", listOf("IMAGE"),
            JSONObject().put("samples", JSONArray().put("LATENT")).put("vae", JSONArray().put("VAE"))))
        info.put("SaveImage", node("SaveImage", "image", emptyList(),
            JSONObject().put("images", JSONArray().put("IMAGE")).put("filename_prefix", JSONArray().put("STRING").put(JSONObject().put("default", "Kroma"))), outputNode = true))
        return info.toString()
    }

    // ───────────────────────── 工具 ─────────────────────────

    private fun writeHead(out: BufferedOutputStream, type: String) {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
    }

    private fun sendJson(out: BufferedOutputStream, json: String, code: Int = 200) {
        val b = json.toByteArray()
        val reason = when (code) { 400 -> "Bad Request"; 404 -> "Not Found"; 503 -> "Service Unavailable"; else -> "OK" }
        out.write(("HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(b); out.flush()
    }

    private fun sse(out: BufferedOutputStream, json: String) {
        out.write("data: $json\n\n".toByteArray())
    }

    private fun sseError(out: BufferedOutputStream, msg: String) {
        writeHead(out, "text/event-stream; charset=utf-8")
        runCatching { sse(out, """{"type":"error","message":"${msg.replace("\"", "'")}"}"""); out.flush() }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = input.read(b, off, n - off); if (r < 0) break; off += r }
        return b
    }
}
