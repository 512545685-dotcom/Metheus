package dev.kroma.open

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * The model files and how they get onto the phone.
 */
class Models(private val ctx: Context) {
    private val privateRoot: File by lazy { filesRoot(ctx) }
    val root: File get() = Folders.modelsRoot(ctx)
    val bundle get() = resolveFile("krea_bundle")
    private val prefs = ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE).also { LoraBrowse.hfMirror = it.getBoolean("hf_mirror", false) }

    @Volatile private var installedCache: Pair<Long, List<Pack>>? = null
    fun invalidateCache() { installedCache = null }

    /** 双目录解析：优先公共 Download/Metheus，不存在则回退私有 files 目录 */
    fun resolveFile(relPath: String, pubRoot: File = root): File {
        val pub = File(pubRoot, relPath)
        if (pub.exists()) return pub
        val priv = File(privateRoot, relPath)
        return if (priv.exists()) priv else pub
    }

    private fun fileLength(relPath: String, pubRoot: File = root): Long {
        val pub = File(pubRoot, relPath)
        if (pub.exists()) return pub.length()
        val priv = File(privateRoot, relPath)
        return if (priv.exists()) priv.length() else 0L
    }

    /** Where the models come from: the repository of this phone's NPU generation ([SERVERS]). There is nothing to type in. */
    val server: String get() = Chip.detect()?.let { SERVERS[it.tag] }.orEmpty()

    /** [extra]: edit files, or added to a pack after its first release; the model draws without it */
    class Item(val path: String, val url: String, val size: Long, val sha: String, val group: String, val extra: Boolean = false)
    /** A named part of a pack ("DiT", "text encoder"...), for showing what a download size consists of. */
    class Group(val id: String, val name: String)
    /** Something the user can tick: a model (at least one is needed to generate) or an option. */
    class Pack(val id: String, val name: String, val isModel: Boolean, val groups: List<Group>)

    /** The packs the user chose to keep on this phone (ids). */
    var chosen: Set<String>
        get() = prefs.getStringSet("packs", emptySet())!!
        set(v) { prefs.edit().putStringSet("packs", v).apply(); invalidateCache() }
    var noBase: Set<String>
        get() = prefs.getStringSet("packs_nobase", emptySet())!!
        set(v) { prefs.edit().putStringSet("packs_nobase", v).apply(); invalidateCache() }
    fun hasBase(id: String) = id !in noBase

    @Volatile private var mCache: Triple<Long, Long, JSONObject>? = null
    private fun manifest(pubRoot: File = root): JSONObject? {
        val f = resolveFile("manifest.json", pubRoot); if (!f.exists()) return null
        val stamp = f.lastModified(); val len = f.length()
        mCache?.let { (t, n, j) -> if (t == stamp && n == len) return j }
        val t = System.currentTimeMillis()
        return runCatching { JSONObject(f.readText()) }.getOrNull()?.takeIf { it.has("packs") }?.also {
            // SDXL's INT8 set has a name of its own: the app before 0.13.2 cannot run it
            it.optJSONObject("sets")?.let { s -> s.optJSONArray("sdxl~xi8")?.let { v -> s.put("sdxl~i8", v) } }
            mCache = Triple(stamp, len, it)
            Logs.add("manifest read · ${len / 1024} KB · ${System.currentTimeMillis() - t} ms (${f.parentFile?.absolutePath})") }
    }
    private fun groups(a: org.json.JSONArray) = (0 until a.length()).map { a.getJSONObject(it).let { o -> Group(o.getString("g"), tr(o.getString("name"), o.optString("name_ko", o.getString("name")))) } }

    /** Every pack the server offers, from the manifest saved by the last fetch. */
    fun offered(): List<Pack> = (manifest()?.let { packObjs(it, LEVEL) }?.let { a -> a.map { it.let { o ->
        Pack(o.getString("id"), tr(o.getString("name"), o.optString("name_ko", o.getString("name"))), o.optString("kind") == "model", groups(o.getJSONArray("groups"))) } }.sortedBy { if (it.id == "yue") 1 else 0 } } ?: emptyList())
        .filter { p -> Chip.detect()?.animaOnly != true || p.id == "anima" || (!p.isModel && p.id != "upscale") }
        .filter { p -> p.id != "zimage" || ZImageGen.chipOk(Chip.detect()) }
        // 8s Gen 4 and 8s Gen 3 run on the int8-only path: SDXL stopped the DSP there (forced test on 8 Gen 2), the upscaler and
        // the song model were not run on it, so they stay off until they are
        .filter { p -> Chip.detect()?.noFp16 != true || p.id == "sdxl" && manifest()?.optJSONObject("sets")?.has("sdxl~i8") == true || (!p.id.startsWith("sdxl") && p.id != "upscale" && p.id != "yue") }
    /** the pack's one weight format when it comes in no other ("fmt" of a "packs2" entry) */
    private fun oneFmt(id: String): String? = manifest()?.let { packObjs(it, LEVEL) }?.firstOrNull { it.getString("id") == id }?.optString("fmt")?.takeIf { it.isNotEmpty() }
    fun baseGroups(): List<Group> = manifest()?.optJSONArray("base")?.let { groups(it) } ?: emptyList()

    private fun set(m: JSONObject, name: String, extra: Boolean = false): List<Item> {
        val a = m.getJSONObject("sets").optJSONArray(name) ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it).let { o -> Item(o.getString("p"), o.optString("u", o.getString("p")), o.getLong("n"), o.getString("h"), o.optString("g"), extra) } }
    }
    private fun laid(base: List<Item>, over: List<Item>) = if (over.isEmpty()) base else over.map { it.path }.toSet().let { r -> base.filter { it.path !in r } + over }
    private fun added(m: JSONObject, id: String): List<Item> = ADD.flatMap { a -> laid(set(m, "$id~$a", true), if (teFmt(id) == "q8") set(m, "$id~$a~te8", true) else emptyList()) }

    fun filesOf(id: String, chip: Chip): List<Item> = allFilesOf(id, chip).filter { hasBase(id) || !isBase(it) }
    fun isBase(it: Item) = it.group == "dit" && !it.path.endsWith("/krea.txt")
    fun allFilesOf(id: String, chip: Chip): List<Item> = manifest()?.let { m ->
        val all = set(m, id) + set(m, "$id@${chip.tag}")
        val v = fmt(id).takeIf { it != "f16" }?.let { set(m, "$id~$it") }.orEmpty() + teFmt(id).takeIf { it != "f16" }?.let { set(m, "$id~te8") }.orEmpty()
        val withFmt = if (v.isEmpty()) all else v.map { it.path }.toSet().let { r -> all.filter { it.path !in r } + v }
        val vt = ver(id).takeIf { it != versions(id).first() }?.let { "v" + it.replace(".", "") }
        val vv = vt?.let { t -> val base = set(m, "$id~$t"); val f = fmt(id); val q = if (f == "f16") emptyList() else set(m, "$id~$t~$f")
            if (f != "f16" && q.isEmpty()) emptyList() else if (q.isEmpty()) base else q.map { it.path }.toSet().let { r -> base.filter { it.path !in r } + q } }.orEmpty()
        (if (vv.isEmpty()) withFmt else vv.map { it.path }.toSet().let { r -> withFmt.filter { it.path !in r } + vv }) + (if (editOn(id)) editFiles(id) else emptyList()) + added(m, id)
    } ?: emptyList()

    fun versions(id: String): List<String> = listOf(if (id == "anima") "1.1" else "") + (manifest()?.getJSONObject("sets")?.keys()?.asSequence()
        ?.mapNotNull { Regex("^" + Regex.escape(id) + "~v(\\d)(\\d+[a-z]?)$").find(it)?.let { r -> r.groupValues[1] + "." + r.groupValues[2] } }?.toList()?.sorted() ?: emptyList())
    fun ver(id: String): String = prefs.getString("ver_$id", null)?.takeIf { it in versions(id) } ?: versions(id).first()
    fun setVer(id: String, v: String) { prefs.edit().putString("ver_$id", v).apply(); invalidateCache() }

    private fun editSet(m: JSONObject, id: String): String? = EDIT.filter { it != "edit3" || Chip.detect()?.noFp16 != true }.map { "$id~$it" }.firstOrNull { m.getJSONObject("sets").has(it) }
    fun hasEdit(id: String) = manifest()?.let { editSet(it, id) } != null
    fun editOn(id: String) = prefs.getBoolean("edit_$id", false) && hasEdit(id)
    fun setEdit(id: String, on: Boolean) { prefs.edit().putBoolean("edit_$id", on).apply(); invalidateCache() }
    fun editFiles(id: String): List<Item> = manifest()?.let { m -> editSet(m, id)?.let { n -> laid(laid(set(m, n, true), if (fmt(id) == "f16") emptyList() else set(m, "$n~i8", true)), if (teFmt(id) == "q8") set(m, "$n~te8", true) else emptyList()) } } ?: emptyList()

    fun formats(id: String): List<String> = manifest()?.getJSONObject("sets")?.let { s ->
        oneFmt(id)?.let { return@let listOf(it) }
        if (Chip.detect()?.noFp16 == true && s.has("$id~i8")) return@let listOf("i8")
        listOf("f16") + listOf("i8", "q4").filter { s.has("$id~$it") } + listOf("q8").filter { s.has("$id~$it") && prefs.getString("fmt_have_$id", "f16") == "q8" } } ?: listOf("f16")
    fun fmt(id: String): String {
        val fmts = formats(id)
        val def = if (Chip.detect()?.noFp16 == true && "i8" in fmts || "f16" !in fmts) fmts[0] else "f16"
        return prefs.getString("fmt_$id", def)!!.takeIf { it in fmts } ?: def
    }
    fun setFmt(id: String, f: String) { prefs.edit().putString("fmt_$id", f).apply(); invalidateCache() }
    fun teFormats(id: String): List<String> = manifest()?.getJSONObject("sets")?.let { s -> if (s.has("$id~te8")) listOf("f16", "q8") else listOf("f16") } ?: listOf("f16")
    fun teFmt(id: String): String = prefs.getString("tfmt_$id", "f16")!!.takeIf { it in teFormats(id) } ?: "f16"
    fun setTeFmt(id: String, f: String) { prefs.edit().putString("tfmt_$id", f).apply(); invalidateCache() }
    var hfMirror: Boolean get() = prefs.getBoolean("hf_mirror", false); set(v) { prefs.edit().putBoolean("hf_mirror", v).apply(); LoraBrowse.hfMirror = v }

    fun countInstall(id: String, chip: Chip) { runCatching {
        val u = filesOf(id, chip).firstOrNull { it.url.startsWith("https://") && "/resolve/main/" in it.url }?.url ?: return
        val base = u.substring(0, u.indexOf("/resolve/main/") + 14)
        (URL(viaMirror(base + "config.json")).openConnection() as HttpURLConnection).run { connectTimeout = 8000; readTimeout = 8000; responseCode; disconnect() } } }
    private fun viaMirror(u: String) = if (hfMirror) u.replaceFirst("https://huggingface.co/", "https://hf-mirror.com/") else u

    fun applyFormats(ids: Set<String>) {
        val wRoot = root
        val m = manifest(wRoot) ?: return
        for (id in ids) {
            val have = prefs.getString("ver_have_$id", versions(id).first())!!; val want = ver(id)
            if (have == want) continue
            allFilesOf(id, Chip.detect() ?: continue).filter { isBase(it) }.forEach { File(wRoot, it.path).delete(); File(wRoot, it.path + ".part").delete() }
            prefs.edit().putString("ver_have_$id", want).apply(); Logs.add("model version $id: $have -> $want")
        }
        for (id in ids) {
            val have = prefs.getString("fmt_have_$id", "f16")!!; val want = fmt(id)
            if (have == want) continue
            (listOf("q8", "q4", "i8").flatMap { set(m, "$id~$it") } + EDIT.flatMap { set(m, "$id~$it~i8") }).map { it.path }.toSet().forEach { File(wRoot, it).delete(); File(wRoot, "$it.part").delete() }
            prefs.edit().putString("fmt_have_$id", want).apply(); Logs.add("weight format $id: $have -> $want")
        }
        for (id in ids) {
            val have = prefs.getString("tfmt_have_$id", "f16")!!; val want = teFmt(id)
            if (have == want) continue
            (set(m, "$id~te8") + EDIT.flatMap { set(m, "$id~$it~te8") }).map { it.path }.toSet().forEach { File(wRoot, it).delete(); File(wRoot, "$it.part").delete() }
            prefs.edit().putString("tfmt_have_$id", want).apply(); Logs.add("encoder format $id: $have -> $want")
        }
        invalidateCache()
    }
    fun baseFiles(chip: Chip): List<Item> = manifest()?.let { set(it, "base") + set(it, "base@${chip.tag}") } ?: emptyList()

    /** Everything the chosen packs need. */
    fun needed(chip: Chip, ids: Set<String> = chosen): List<Item> = (baseFiles(chip) + ids.flatMap { filesOf(it, chip) }).distinctBy { it.path }

    /** Present with the right size in either public or private root. */
    fun missing(items: List<Item>, pubRoot: File = root) = items.filter { fileLength(it.path, pubRoot) != it.size }

    /** The chosen packs (plus any model pack already complete on disk) that are completely on the phone (with the base). */
    fun installed(chip: Chip): List<Pack> {
        val now = System.currentTimeMillis()
        installedCache?.let { (ts, list) -> if (now - ts < 2000L) return list }

        val curRoot = root
        if (manifest(curRoot) == null) {
            Logs.add("models: manifest.json missing/unreadable at $curRoot (fallback $privateRoot)")
            return emptyList()
        }
        val mb = missing(baseFiles(chip), curRoot)
        if (mb.isNotEmpty()) {
            Logs.add("models: base files missing/changed: " + mb.take(5).joinToString { f -> f.path + " (清单 " + f.size / 1048576 + "MB, 盘上 " + fileLength(f.path, curRoot) / 1048576 + "MB)" })
            return emptyList()
        }
        val r = offered().filter { p ->
            if (p.id !in chosen && !p.isModel) return@filter false
            val req = filesOf(p.id, chip).filter { f -> !f.extra }
            // 短路：发现第 1 个文件缺失或尺寸不符立即跳过，避免全量扫 FUSE 文件系统
            req.isNotEmpty() && req.all { f -> fileLength(f.path, curRoot) == f.size }
        }
        if (r.isEmpty()) {
            val p = offered().firstOrNull { it.id in chosen } ?: offered().firstOrNull { it.isModel }
            if (p != null) {
                val mf = missing(filesOf(p.id, chip).filter { f -> !f.extra }, curRoot)
                Logs.add("models: ${p.id} 未安装：${mf.size} 个文件缺失/尺寸不符，例：" + mf.take(4).joinToString { f -> f.path + " (清单 " + f.size / 1048576 + "MB, 盘上 " + fileLength(f.path, curRoot) / 1048576 + "MB)" })
            }
        }
        installedCache = now to r
        return r
    }
    fun has(id: String, chip: Chip) = installed(chip).any { it.id == id }

    /** Everything chosen is on the phone, and that includes at least one model. */
    fun ready(chip: Chip) = installed(chip).let { i -> i.any { it.isModel } && chosen.all { id -> i.any { it.id == id } } }

    fun freeBytes() = StatFs(root.absolutePath).availableBytes

    fun onWifi(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    /** The app's newest version by the saved manifest ("app": {package: {"code", "name", "url"}}): its name and page, or null when this one is as new */
    fun newerApp(): Pair<String, String>? = manifest()?.optJSONObject("app")?.optJSONObject(BuildConfig.APPLICATION_ID)
        ?.takeIf { o -> o.optInt("code", 0) > BuildConfig.VERSION_CODE }?.let { o -> o.optString("name") to o.optString("url") }?.takeIf { (n, u) -> n.isNotEmpty() && u.startsWith("http") }

    /** Reads the server's manifest and saves it; [offered] and [needed] answer from the saved copy. */
    fun fetchManifest() {
        val text = (URL(viaMirror("$server/manifest.json")).openConnection() as HttpURLConnection).run {
            connectTimeout = 15000; readTimeout = 30000
            if (responseCode != 200) error("manifest.json: HTTP $responseCode")
            inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
        if (!JSONObject(text).has("packs")) error("the model server's manifest is from an older layout")
        val wRoot = root
        wRoot.mkdirs()
        File(wRoot, "manifest.json").writeText(text)
        invalidateCache()
    }

    fun download(items: List<Item>, stop: () -> Boolean, progress: (Long, Long, String) -> Unit) {
        val wRoot = root
        val todo = missing(items, wRoot)
        val total = todo.sumOf { it.size }
        val next = java.util.concurrent.atomic.AtomicInteger(0)
        val seen = java.util.concurrent.ConcurrentHashMap<String, Long>()
        for (it in todo) seen[it.path] = File(wRoot, it.path + ".part").length().coerceAtMost(it.size)
        val failed = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val halt = { stop() || failed.get() != null }
        val workers = List(minOf(DOWNLOADS, maxOf(todo.size, 1))) { thread {
            try {
                while (!halt()) {
                    val it = todo.getOrNull(next.getAndIncrement()) ?: break
                    val dst = File(wRoot, it.path); val part = File(wRoot, it.path + ".part")
                    dst.parentFile?.mkdirs()
                    var tries = 0
                    while (true) {
                        if (halt()) throw InterruptedException()
                        try {
                            fetch(it, part, halt) { n -> seen[it.path] = n; progress(seen.values.sum(), total, it.path) }
                            break
                        } catch (e: InterruptedException) { throw e }
                        catch (e: Exception) {
                            if (++tries >= 8) throw e
                            Logs.add("download retry $tries ${it.path}: ${e.message?.take(120)}")
                            Thread.sleep(2000L * tries)
                        }
                    }
                    val got = sha256(part)
                    if (!got.equals(it.sha, ignoreCase = true)) { part.delete(); error("${it.path}: checksum mismatch, the file was discarded") }
                    dst.delete(); if (!part.renameTo(dst)) error("${it.path}: could not move into place")
                }
            } catch (e: InterruptedException) { }
            catch (e: Throwable) { failed.compareAndSet(null, e) }
        } }
        workers.forEach { it.join() }
        invalidateCache()
        failed.get()?.let { throw it }
        if (stop()) throw InterruptedException()
    }

    private fun fetch(it: Item, part: File, stop: () -> Boolean, onBytes: (Long) -> Unit) {
        var have = part.length()
        if (have > it.size) { part.delete(); have = 0 }
        if (have == it.size) { onBytes(have); return }
        fun enc(p: String) = p.split('/').joinToString("/") { s -> java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20") }
        val abs = it.url.startsWith("https://"); val cut = it.url.indexOf("/resolve/main/")
        val c = URL(viaMirror(if (!abs) "$server/${enc(it.url)}" else if (cut < 0) it.url else it.url.substring(0, cut + 14) + enc(it.url.substring(cut + 14)))).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        try {
            val code = c.responseCode
            if (code == 200 && have > 0) { part.delete(); have = 0 }
            else if (code != 200 && code != 206) error("HTTP $code")
            RandomAccessFile(part, "rw").use { out ->
                out.seek(have)
                c.inputStream.use { ins ->
                    val buf = ByteArray(1 shl 20); var last = 0L
                    while (true) {
                        if (stop()) throw InterruptedException()
                        val n = ins.read(buf); if (n < 0) break
                        out.write(buf, 0, n); have += n
                        if (have - last > (1 shl 20)) { onBytes(have); last = have }
                    }
                }
            }
            if (have != it.size) error("got $have of ${it.size} bytes")
            onBytes(have)
        } finally { c.disconnect() }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val buf = ByteArray(1 shl 20); while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val DOWNLOADS = 4
        fun filesRoot(ctx: Context): File {
            repeat(10) { ctx.getExternalFilesDir(null)?.let { return it }; Thread.sleep(100) }
            val d = File(android.os.Environment.getExternalStorageDirectory(), "Android/data/${ctx.packageName}/files")
            if (d.isDirectory) { android.util.Log.w("Kroma", "external files dir: null, using $d"); return d }
            throw IllegalStateException(ctx.getString(R.string.storage_unavailable))
        }
        private const val HUB = "https://huggingface.co/Pixfanthav/Kroma-Shared/resolve/main"
        const val LEVEL = 13
        private val EDIT = listOf("edit2")
        private val ADD = listOf("add")
        internal fun packObjs(m: JSONObject, level: Int): List<JSONObject> = listOf("packs", "packs2").flatMap { k -> m.optJSONArray(k)?.let { a -> (0 until a.length()).map { i -> a.getJSONObject(i) } } ?: emptyList() }
            .filter { it.optInt("min", 0) <= level }
        val SERVERS = mapOf("8gen1" to "", "8gen2" to HUB, "8gen3" to HUB, "8elite" to HUB, "8elite_gen5" to HUB)
    }
}
