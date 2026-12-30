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
    @Volatile private var lastFile: File? = null
    @Volatile private var lastError: String? = null
    private var latch: CountDownLatch? = null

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
    fun noteGen(gen: String?) { genInfo = gen }
    fun isApi(): Boolean = active != null

    fun finish(ok: Boolean, err: String?) {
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
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore('?')
            val query = if ('?' in rawTarget) parseQuery(rawTarget.substringAfter('?')) else emptyMap()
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

    private fun generate(ctx: Context, out: BufferedOutputStream, body: ByteArray) {
        var act = MainActivity.instance
        if (act == null) {
            Logs.add("api: no UI instance — relaunching the activity (system recycled it)")
            runCatching {
                ctx.startActivity(
                    Intent(ctx, HomeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
            }.onFailure { Logs.add("api: relaunch failed: ${it.message}") }
            val t0 = System.currentTimeMillis()
            while (MainActivity.instance == null && System.currentTimeMillis() - t0 < 6000) Thread.sleep(100)
            act = MainActivity.instance
            if (act == null) {
                Logs.add("api: relaunch did not produce a UI instance in 6 s — refusing")
                sseError(out, "Metheus-Qing is not running and could not start itself. Open the app once (and allow Display-over-other-apps in its settings).")
                return
            }
            Logs.add("api: UI instance back in ${System.currentTimeMillis() - t0} ms")
        }
        if (act.running || active != null) {
            Logs.add("api: rejected busy (running=${act.running}, api=${active != null})")
            sseError(out, "busy: another generation is running")
            return
        }

        val reqJson = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            Logs.add("api: invalid json: ${e.message}")
            sseError(out, "invalid json: ${e.message}")
            return
        }

        val job = try {
            buildJob(act, reqJson)
        } catch (e: Exception) {
            Logs.add("api: bad request: ${e.message}")
            sseError(out, "bad request: ${e.message}")
            return
        }
        if (job.prompt.isBlank()) {
            Logs.add("api: rejected empty prompt")
            sseError(out, "empty prompt")
            return
        }

        active = job; lastFile = null; lastError = null; doneAt = 0; genInfo = null
        latch = CountDownLatch(1)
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
        while (System.currentTimeMillis() < deadline) {
            if (latch?.await(200, TimeUnit.MILLISECONDS) == true) break
            val total = act.stepsNow.coerceAtLeast(job.steps)
            val step = act.stepNow.coerceAtLeast(0)
            val pct = if (total > 0) (step * 100 / total).coerceIn(0, 99) else 0
            runCatching {
                val elapsedMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                val etaJson = bridgeEtaMs?.toString() ?: "null"
                sse(out, """{"type":"progress","step":$step,"total_steps":$total,"percent":$pct,"elapsed_ms":$elapsedMs,"eta_ms":$etaJson}""")
                out.flush()
            }
        }
        bridgeEtaMs = null
        if (latch?.count == 1L) {
            Logs.add("api: generation timed out")
            runCatching {
                sse(out, """{"type":"error","message":"timeout after 30 minutes"}""")
                out.flush()
            }
            active = null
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

    private fun buildJob(act: MainActivity, req: JSONObject): MainActivity.Job {
        val customModel = req.optString("custom_model", "").trim()
        val model = req.optString("model", "").ifEmpty { act.prefs.getString("model", "") ?: "krea" }
        val steps = req.optInt("steps", 0).takeIf { it > 0 } ?: act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8)
        val w0 = req.optInt("width", 0)
        val h0 = req.optInt("height", 0)
        val size = req.optInt("size", 0)
        val rawPrompt = req.optString("prompt", "")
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
        val expanded = act.expandPromptFor(model, rawPrompt)
        return MainActivity.Job(
            expanded, steps, seed, w, h, model, loras, raw = rawPrompt,
            format = req.optString("format", "rgb").trim().lowercase(),
            sampler = reqSampler, scheduler = reqSched
        )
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

    private fun writeHead(out: BufferedOutputStream, type: String) {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
    }

    private fun sendJson(out: BufferedOutputStream, json: String) {
        val b = json.toByteArray()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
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
