package dev.kroma.open

import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/*
 * Local prompt templates: each template has a header prompt, a footer prompt and up to three injection keywords
 * (header, footer, total). Templates are kept per model series (ModelKind, the same key the LoRA templates use), so
 * Anima's templates only ever apply to Anima, MOSS's to MOSS, and so on.
 *
 * Editing a template never touches the prompt box. On send, keywords in the prompt are replaced by the template's
 * text (all templates of the model series; non-recursive), without modifying what the user typed. The Inject button
 * is the only thing that writes into the prompt box; it checks the box's actual content (and the fingerprint of the
 * text last injected from that template) so nothing is added twice.
 *
 * Stored in prefs `prompt_tpl_<series>`: {"selected": "<id>", "templates": [{id,name,headerPrompt,headerKeyword,
 * footerPrompt,footerKeyword,globalKeyword,createdAt,updatedAt}]}; the injection records in `prompt_inj_<series>`;
 * the global keyword switch in `prompt_tpl_on`.
 */

internal class PromptTpl(
    val id: String,
    var name: String,
    var header: String = "",
    var headerKw: String = "",
    var footer: String = "",
    var footerKw: String = "",
    var globalKw: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = createdAt,
)

internal class PromptTplState(val templates: MutableList<PromptTpl>, var selected: String, var fixedHead: String = "", var fixedTail: String = "")

private const val PT_KEY = "prompt_tpl_"
private const val PT_INJ_KEY = "prompt_inj_"
private const val PT_ON_KEY = "prompt_tpl_on"
private const val PT_FIXED_KEY = "prompt_tpl_fixed"

internal fun MainActivity.ptplState(series: String): PromptTplState {
    val o = runCatching { org.json.JSONObject(prefs.getString(PT_KEY + series, "{}") ?: "{}") }.getOrNull() ?: org.json.JSONObject()
    val a = o.optJSONArray("templates") ?: org.json.JSONArray()
    val list = (0 until a.length()).mapNotNull { i ->
        val t = a.optJSONObject(i) ?: return@mapNotNull null
        PromptTpl(t.optString("id").ifEmpty { UUID.randomUUID().toString() }, t.optString("name"),
            t.optString("headerPrompt"), t.optString("headerKeyword"), t.optString("footerPrompt"), t.optString("footerKeyword"),
            t.optString("globalKeyword"), t.optLong("createdAt", 0), t.optLong("updatedAt", 0))
    }.toMutableList()
    return PromptTplState(list, o.optString("selected", ""), o.optString("fixedHead", ""), o.optString("fixedTail", ""))
}

internal fun MainActivity.ptplWrite(series: String, st: PromptTplState) {
    val a = org.json.JSONArray()
    for (t in st.templates) a.put(org.json.JSONObject()
        .put("id", t.id).put("name", t.name)
        .put("headerPrompt", t.header).put("headerKeyword", t.headerKw)
        .put("footerPrompt", t.footer).put("footerKeyword", t.footerKw)
        .put("globalKeyword", t.globalKw)
        .put("createdAt", t.createdAt).put("updatedAt", t.updatedAt))
    val o = org.json.JSONObject().put("selected", st.selected).put("templates", a)
        .put("fixedHead", st.fixedHead).put("fixedTail", st.fixedTail)
    prefs.edit().putString(PT_KEY + series, o.toString()).apply()
}

internal fun MainActivity.ptplList(series: String): MutableList<PromptTpl> = ptplState(series).templates
internal fun MainActivity.ptplSelected(series: String): String = ptplState(series).selected
internal fun MainActivity.ptplEnabled(): Boolean = prefs.getBoolean(PT_ON_KEY, true)

/** 固定注入独立开关（默认开；关掉后头/尾固定注入停用，常规关键词展开不受影响） */
internal fun MainActivity.ptplFixedEnabled(): Boolean = prefs.getBoolean(PT_FIXED_KEY, true)

internal fun MainActivity.ptplSetSelected(series: String, id: String) {
    val st = ptplState(series); st.selected = id; ptplWrite(series, st)
}

/** the name on the main screen: the chosen template of this model series, or the module's name when none is chosen */
internal fun MainActivity.ptplLabel(): String {
    val st = ptplState(loraSeries(loraModel))
    return st.templates.firstOrNull { it.id == st.selected }?.name?.ifBlank { tr(R.string.ptpl_untitled) } ?: tr(R.string.ptpl_title)
}

/** a template's (keyword, replacement) pairs: header keyword -> header, footer keyword -> footer, total keyword -> both, in that order */
internal fun PromptTpl.kwPairs(): List<Pair<String, String>> {
    val out = ArrayList<Pair<String, String>>()
    val h = header.trim(); val f = footer.trim()
    if (headerKw.trim().isNotEmpty() && h.isNotEmpty()) out += headerKw.trim() to h
    if (footerKw.trim().isNotEmpty() && f.isNotEmpty()) out += footerKw.trim() to f
    val gk = globalKw.trim()
    if (gk.isNotEmpty()) {
        val both = listOf(h, f).filter { it.isNotEmpty() }.joinToString(", ")
        if (both.isNotEmpty()) out += gk to both
    }
    return out
}

/** collapse doubled separators/spaces that replacement can leave behind, without touching the words themselves */
private fun tidyPrompt(s: String): String {
    var out = s.trim()
    out = out.replace(Regex("\\s*,\\s*"), ", ")
    out = out.replace(Regex("(,\\s*){2,}"), ", ")
    out = out.replace(Regex("^[\\s,]+"), "").replace(Regex("[\\s,]+$"), "")
    return out
}

/** 固定注入块里的关键词（中/英文逗号分隔）：去空、去重、保序 */
private fun fixedTokens(s: String): List<String> {
    val out = LinkedHashSet<String>()
    for (part in s.split(',', '，')) { val v = part.trim(); if (v.isNotEmpty()) out.add(v) }
    return out.toList()
}

/** 头部/尾部固定注入的关键词检查：只接受当前系列模板的头部/尾部关键词（总注入关键词、未知词、空文本都报错） */
internal fun MainActivity.ptplFixedError(series: String, head: String, tail: String): String? {
    val st = ptplState(series)
    for ((which, raw) in listOf(tr(R.string.ptpl_fixed_head) to head, tr(R.string.ptpl_fixed_tail) to tail)) {
        for (kw in fixedTokens(raw)) {
            if (st.templates.any { it.globalKw.trim() == kw }) return tr(R.string.ptpl_fixed_global, which, kw)
            val text = st.templates.firstOrNull { it.headerKw.trim() == kw }?.header?.trim()?.takeIf { it.isNotEmpty() }
                ?: st.templates.firstOrNull { it.footerKw.trim() == kw }?.footer?.trim()?.takeIf { it.isNotEmpty() }
            val known = st.templates.any { it.headerKw.trim() == kw || it.footerKw.trim() == kw }
            if (!known) return tr(R.string.ptpl_fixed_unknown, which, kw)
            if (text == null) return tr(R.string.ptpl_fixed_empty, which, kw)
        }
    }
    return null
}

/**
 * The prompt to send for [model]: every keyword of every saved template of that model series is replaced by its
 * template's text (single pass, longest keyword first, replacements are never scanned again). The caller's text is
 * left untouched; the switch in the template page turns the expansion off for every entry point.
 *
 * 固定注入：头部/尾部固定注入块里的关键词（只认头部/尾部关键词）各自解析成模板文本，无论提示词里有没有这些关键词，
 * 都按块拼到头部/尾部；提示词里已经包含的文本不再重复拼（防重）。空提示词仍按原规则不注入。
 */
internal fun MainActivity.expandPromptFor(model: String, raw: String): String {
    if (!ptplEnabled() || raw.isEmpty()) return raw
    val series = loraSeries(model)
    val st = ptplState(series)
    val map = LinkedHashMap<String, String>()
    for (t in st.templates) for ((k, v) in t.kwPairs()) if (k !in map) map[k] = v
    var s = raw
    if (map.isNotEmpty()) {
        val keys = map.keys.sortedByDescending { it.length }
        val re = Regex(keys.joinToString("|") { Regex.escape(it) })
        s = tidyPrompt(re.replace(s) { m -> map[m.value] ?: m.value })
    }
    if (!ptplFixedEnabled() || (st.fixedHead.isBlank() && st.fixedTail.isBlank())) return s
    fun fixedText(kw: String): String? {
        for (t in st.templates) {
            if (t.headerKw.trim() == kw) return t.header.trim().takeIf { it.isNotEmpty() }
            if (t.footerKw.trim() == kw) return t.footer.trim().takeIf { it.isNotEmpty() }
        }
        return null
    }
    val added = ArrayList<String>()
    val headParts = ArrayList<String>()
    for (kw in fixedTokens(st.fixedHead)) {
        val text = fixedText(kw) ?: continue
        if (s.contains(text) || added.any { it.contains(text) || text.contains(it) }) continue
        headParts.add(text)
    }
    if (headParts.isNotEmpty()) {
        s = headParts.joinToString(", ") + (if (s.isBlank()) "" else ", " + s)
        added.addAll(headParts)
    }
    val tailParts = ArrayList<String>()
    for (kw in fixedTokens(st.fixedTail)) {
        val text = fixedText(kw) ?: continue
        if (s.contains(text) || added.any { it.contains(text) || text.contains(it) }) continue
        tailParts.add(text)
    }
    if (tailParts.isNotEmpty()) s = (if (s.isBlank()) "" else s + ", ") + tailParts.joinToString(", ")
    return s
}

/** the token limit of [model] at [w] x [h] (the same numbers the prompt counter on the main screen shows) */
internal fun MainActivity.promptLimitFor(model: String, w: Int, h: Int): Int = when (model) {
    "anima" -> AnimaGen.CTX - 12
    "yue" -> 3000
    "moss", "klein", "klein9", "zimage" -> 500
    "sdxl" -> 300
    else -> {
        val suffix = runCatching { org.json.JSONObject(File(models.root, "krea/template.json").readText()).getJSONArray("suffix").length() }.getOrDefault(5)
        KreaGen.textCap(w, h) - suffix
    }
}

/** a foreground span for a keyword in the prompt box (our own type, so only these are removed on refresh) */
private class PromptKwSpan(color: Int) : android.text.style.ForegroundColorSpan(color)

/** all non-empty keywords of the model series' templates (the prompt box highlights them in the accent colour) */
internal fun MainActivity.promptKeywords(): List<String> {
    val out = LinkedHashSet<String>()
    for (t in ptplList(loraSeries(loraModel))) for (k in listOf(t.headerKw, t.footerKw, t.globalKw)) {
        val v = k.trim(); if (v.isNotEmpty()) out.add(v)
    }
    return out.toList()
}

/** paints the injection keywords found in the prompt box with the generate button's colour; other text stays as it is */
internal fun MainActivity.highlightPromptKeywords(et: EditText) {
    val e = et.text ?: return
    for (sp in e.getSpans(0, e.length, PromptKwSpan::class.java)) e.removeSpan(sp)
    if (!ptplEnabled()) return
    val kws = promptKeywords().sortedByDescending { it.length }
    if (kws.isEmpty()) return
    val text = e.toString()
    for (k in kws) {
        var from = 0
        while (true) {
            val at = text.indexOf(k, from)
            if (at < 0) break
            e.setSpan(PromptKwSpan(ACCENT), at, at + k.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            from = at + k.length
        }
    }
}

// ---------------------------------------------------------------- Injection

private fun fp(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

private fun MainActivity.injRecord(series: String): org.json.JSONObject =
    runCatching { org.json.JSONObject(prefs.getString(PT_INJ_KEY + series, "{}") ?: "{}") }.getOrDefault(org.json.JSONObject())

internal class PromptInject(val text: String, val addedHeader: Boolean, val addedFooter: Boolean)

/**
 * Manual injection of [tpl] into the prompt box's text [current]: the header goes in front, the footer at the end.
 * A part is skipped only when the box actually contains it AND the fingerprint of that part was recorded from this
 * template (so a template whose text changed may inject its new text again, and text the user deleted comes back).
 * Both decisions are made on the text as it was before this injection.
 */
internal fun MainActivity.injectPromptTemplate(tpl: PromptTpl, current: String): PromptInject {
    val series = loraSeries(loraModel)
    val h = tpl.header.trim(); val f = tpl.footer.trim()
    val rec = injRecord(series).optJSONObject(tpl.id)
    val alreadyH = h.isNotEmpty() && current.contains(h) && rec?.optString("h") == fp(h)
    val alreadyF = f.isNotEmpty() && current.contains(f) && rec?.optString("f") == fp(f)
    val addH = h.isNotEmpty() && !alreadyH
    val addF = f.isNotEmpty() && !alreadyF
    if (!addH && !addF) return PromptInject(current, false, false)
    var s = current.trim()
    if (addH) s = if (s.isEmpty()) h else "$h, $s"
    if (addF) s = if (s.isEmpty()) f else "$s, $f"
    val o = injRecord(series); val r = org.json.JSONObject()
    if (h.isNotEmpty() && s.contains(h)) r.put("h", fp(h))
    if (f.isNotEmpty() && s.contains(f)) r.put("f", fp(f))
    o.put(tpl.id, r)
    prefs.edit().putString(PT_INJ_KEY + series, o.toString()).apply()
    return PromptInject(s, addH, addF)
}

/** a template's three keyword fields with their shown names, for the uniqueness check and its message */
private fun PromptTpl.kwFields(): List<Pair<String, String>> = listOf(
    tr(R.string.ptpl_f_header) to headerKw.trim(),
    tr(R.string.ptpl_f_footer) to footerKw.trim(),
    tr(R.string.ptpl_f_global) to globalKw.trim(),
)

/**
 * The save-time check: the name must be unique within the series, and the non-empty keywords must be unique within
 * the series (the template itself included) and none may contain another — all compared case-sensitively, after
 * trimming. Returns the message to show, or null when the template may be saved.
 */
internal fun MainActivity.ptplValidate(series: String, editing: PromptTpl): String? {
    val name = editing.name.trim()
    if (name.isEmpty()) return tr(R.string.ptpl_name_empty)
    val st = ptplState(series)
    if (st.templates.any { it.id != editing.id && it.name.trim() == name }) return tr(R.string.ptpl_name_dup, name)
    val all = ArrayList<Triple<String, String, String>>()      // template name, field, keyword
    for (t in st.templates) if (t.id != editing.id) for ((label, kw) in t.kwFields()) if (kw.isNotEmpty()) all.add(Triple(t.name.ifBlank { tr(R.string.ptpl_untitled) }, label, kw))
    for ((label, kw) in editing.kwFields()) if (kw.isNotEmpty()) all.add(Triple(name, label, kw))
    for (i in all.indices) for (j in i + 1 until all.size) {
        val a = all[i]; val b = all[j]
        if (a.third == b.third) return tr(R.string.ptpl_kw_dup, a.third, a.first, a.second, b.first, b.second)
        if (a.third.contains(b.third)) return tr(R.string.ptpl_kw_contains, a.third, b.third, a.first, a.second)
        if (b.third.contains(a.third)) return tr(R.string.ptpl_kw_contains, b.third, a.third, b.first, b.second)
    }
    return null
}

internal fun MainActivity.ptplSave(series: String, tpl: PromptTpl) {
    val st = ptplState(series)
    val i = st.templates.indexOfFirst { it.id == tpl.id }
    if (i >= 0) st.templates[i] = tpl else st.templates.add(tpl)
    if (st.selected.isEmpty()) st.selected = tpl.id
    ptplWrite(series, st)
}

internal fun MainActivity.ptplDelete(series: String, id: String) {
    val st = ptplState(series)
    st.templates.removeAll { it.id == id }
    if (st.selected == id) st.selected = st.templates.firstOrNull()?.id ?: ""
    ptplWrite(series, st)
    val o = injRecord(series); o.remove(id); prefs.edit().putString(PT_INJ_KEY + series, o.toString()).apply()
}

// ---------------------------------------------------------------- UI

/** the app's colours on a dialog: the platform's white strip and teal buttons do not follow the dark look */
private fun MainActivity.ptplStyle(d: AlertDialog, fill: Int = CARD) {
    d.window?.setBackgroundDrawable(round(fill, 20))
    d.getButton(AlertDialog.BUTTON_POSITIVE)?.apply { setTextColor(ACCENT); setTypeface(typeface, Typeface.BOLD) }
    d.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(MUTED)
}

private fun MainActivity.ptplSmallButton(label: String, onTap: () -> Unit) = button(label, onTap).apply {
    setTextSize(13f); isAllCaps = false; minHeight = px(42); minimumHeight = px(42); setPadding(px(6), 0, px(6), 0)
}

private fun MainActivity.ptplButtonRow(vararg bs: View) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    bs.forEachIndexed { i, b -> addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = px(6) }) }
}

private fun MainActivity.ptplPut(box: LinearLayout, v: View, gap: Int = 8) =
    box.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (box.childCount > 0) topMargin = px(gap) })

private fun MainActivity.ptplField(hint: String, text: String, multi: Boolean = false) = field(EditText(this).apply {
    setText(text); this.hint = hint
    if (multi) { minLines = 3; gravity = Gravity.TOP; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
    else { setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT }
})

/**
 * The manager of the model series' templates: the global keyword switch and a card per template (name, its
 * selection state, header/footer summaries, Use / Edit / Copy / Delete). Changes are saved at once.
 */
internal fun MainActivity.promptTemplatesDialog(promptEt: EditText? = null, after: () -> Unit = {}) {
    val series = loraSeries(loraModel)
    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    var dlg: AlertDialog? = null
    fun fill() {
        list.removeAllViews()
        val st = ptplState(series)
        val sw = toggle(tr(R.string.ptpl_switch), ptplEnabled()) { want ->
            prefs.edit().putBoolean(PT_ON_KEY, want).apply(); promptEt?.let { highlightPromptKeywords(it) }; promptRecount?.invoke(); want
        }
        ptplPut(list, sw.view, 0)
        ptplPut(list, note(tr(R.string.ptpl_switch_hint), 12f))
        // 头部/尾部固定注入：独立开关 + 输入即存（非法关键词保存时弹窗报错并回退）
        val fixedSw = toggle(tr(R.string.ptpl_fixed_switch), ptplFixedEnabled()) { want ->
            prefs.edit().putBoolean(PT_FIXED_KEY, want).apply(); want
        }
        ptplPut(list, fixedSw.view)
        ptplPut(list, note(tr(R.string.ptpl_fixed_switch_hint), 12f))
        val fixedHeadEt = ptplField(tr(R.string.ptpl_fixed_head_hint), st.fixedHead, multi = true)
        val fixedTailEt = ptplField(tr(R.string.ptpl_fixed_tail_hint), st.fixedTail, multi = true)
        ptplPut(list, note(tr(R.string.ptpl_fixed_head), 12f))
        ptplPut(list, fixedHeadEt)
        ptplPut(list, note(tr(R.string.ptpl_fixed_tail), 12f))
        ptplPut(list, fixedTailEt)
        // 输入即保存：停顿 600ms 落盘；合法才写入，非法弹窗报错并把输入回退到上次保存值
        var saveJob: Runnable? = null
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        fun saveFixed() {
            val err = ptplFixedError(series, fixedHeadEt.text.toString(), fixedTailEt.text.toString())
            if (err != null) {
                val d = AlertDialog.Builder(this).setMessage(err).setPositiveButton("OK", null).show()
                ptplStyle(d)
                val st2 = ptplState(series)
                if (fixedHeadEt.text.toString().trim() != st2.fixedHead) fixedHeadEt.setText(st2.fixedHead)
                if (fixedTailEt.text.toString().trim() != st2.fixedTail) fixedTailEt.setText(st2.fixedTail)
                return
            }
            val st2 = ptplState(series)
            st2.fixedHead = fixedHeadEt.text.toString().trim(); st2.fixedTail = fixedTailEt.text.toString().trim()
            ptplWrite(series, st2)
        }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                saveJob?.let { handler.removeCallbacks(it) }
                val r = Runnable { saveFixed() }; saveJob = r
                handler.postDelayed(r, 600)
            }
        }
        fixedHeadEt.addTextChangedListener(watcher)
        fixedTailEt.addTextChangedListener(watcher)
        ptplPut(list, note(tr(R.string.ptpl_fixed_hint), 12f))
        if (st.templates.isEmpty()) ptplPut(list, note(tr(R.string.ptpl_none)))
        for (t in st.templates) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(px(12), px(10), px(12), px(10))
                background = round(CARD, 14).apply { if (t.id == st.selected) setStroke(px(2), ACCENT) }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(text(t.name.ifBlank { tr(R.string.ptpl_untitled) }, 15f, true).apply { maxLines = 2; ellipsize = null },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (t.id == st.selected) head.addView(TextView(this).apply { text = tr(R.string.ptpl_in_use); textSize = 11f; setTextColor(ACCENT) })
            ptplPut(box, head, 0)
            fun summary(prefix: String, s: String) {
                val v = s.trim().replace('\n', ' ')
                if (v.isEmpty()) return
                ptplPut(box, note(prefix + (if (v.length > 60) v.take(60) + "…" else v), 12f), 3)
            }
            summary(tr(R.string.ptpl_f_header_prefix), t.header)
            summary(tr(R.string.ptpl_f_footer_prefix), t.footer)
            val btns = ArrayList<View>()
            btns.add(ptplSmallButton(tr(R.string.ptpl_use)) { ptplSetSelected(series, t.id); fill(); after() })
            btns.add(ptplSmallButton(tr(R.string.ptpl_edit)) { promptTemplateEditor(t.id, series, promptEt) { fill(); after() } })
            btns.add(ptplSmallButton(tr(R.string.ptpl_copy)) {
                val st2 = ptplState(series)
                var n = tr(R.string.ptpl_copy_name, t.name.ifBlank { tr(R.string.ptpl_untitled) })
                var k = 2
                while (st2.templates.any { it.name.trim() == n }) n = tr(R.string.ptpl_copy_name, t.name.ifBlank { tr(R.string.ptpl_untitled) }) + " $k".also { k++ }
                val c = PromptTpl(UUID.randomUUID().toString(), n, t.header, "", t.footer, "", "")
                st2.templates.add(c); ptplWrite(series, st2); fill(); after()
            })
            btns.add(ptplSmallButton(tr(R.string.ptpl_delete)) {
                val d = AlertDialog.Builder(this)
                    .setView(column(text(tr(R.string.ptpl_delete_confirm_title, t.name.ifBlank { tr(R.string.ptpl_untitled) }), 17f, true),
                        note(tr(R.string.ptpl_delete_confirm))))
                    .setPositiveButton(tr(R.string.delete)) { _, _ -> ptplDelete(series, t.id); fill(); after() }
                    .setNegativeButton(tr(R.string.cancel), null).show()
                ptplStyle(d)
                d.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(android.graphics.Color.rgb(0xE5, 0x5B, 0x5B))
            })
            ptplPut(box, ptplButtonRow(*btns.toTypedArray()), 8)
            ptplPut(list, box)
        }
    }
    fill()
    val content = column(
        text(tr(R.string.ptpl_title), 20f, true),
        note(tr(R.string.ptpl_series, ModelKind.of(series)?.family ?: series)),
        list,
        button(tr(R.string.ptpl_new)) { promptTemplateEditor(null, series, promptEt) { fill(); after() } },
        note(tr(R.string.ptpl_hint))
    ).apply { setBackgroundColor(BG) }
    dlg = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(content) }).setPositiveButton("OK", null).show()
    dlg?.let { ptplStyle(it, BG) }
}

/** the picker opened by the template-name button on the main screen: tap a template to choose it (no injection) */
internal fun MainActivity.promptTemplatePicker(promptEt: EditText? = null, after: () -> Unit = {}) {
    val series = loraSeries(loraModel)
    val st = ptplState(series)
    if (st.templates.isEmpty()) {
        val d = AlertDialog.Builder(this)
            .setView(column(text(tr(R.string.ptpl_title), 20f, true), note(tr(R.string.ptpl_none_pick))))
            .setPositiveButton(tr(R.string.ptpl_configure)) { _, _ -> promptTemplatesDialog(promptEt) { after() } }
            .setNegativeButton(tr(R.string.cancel), null).show()
        ptplStyle(d)
        return
    }
    var d: AlertDialog? = null
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    for (t in st.templates) {
        box.addView(button(t.name.ifBlank { tr(R.string.ptpl_untitled) } + if (t.id == st.selected) "  ✓" else "") {
            ptplSetSelected(series, t.id); d?.dismiss(); after()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(6) })
    }
    val content = column(text(tr(R.string.ptpl_choose), 20f, true), note(tr(R.string.ptpl_series, ModelKind.of(series)?.family ?: series)),
        ScrollView(this).apply { addView(box) }).apply { setBackgroundColor(BG) }
    d = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(content) }).setNegativeButton(tr(R.string.cancel), null).show()
    ptplStyle(d, BG)
}

/**
 * The editor of one template: name, header prompt + keyword, footer prompt + keyword, total keyword. Save checks
 * (name and keyword uniqueness, no keyword containing another) and stores; Cancel discards. [id] null creates one.
 */
internal fun MainActivity.promptTemplateEditor(id: String?, series: String, promptEt: EditText? = null, after: () -> Unit = {}) {
    val old = id?.let { tid -> ptplState(series).templates.firstOrNull { it.id == tid } }
    val tpl = old?.let { PromptTpl(it.id, it.name, it.header, it.headerKw, it.footer, it.footerKw, it.globalKw, it.createdAt, it.updatedAt) }
        ?: PromptTpl(UUID.randomUUID().toString(), "")
    val nameEt = ptplField(tr(R.string.ptpl_name), tpl.name)
    val hEt = ptplField(tr(R.string.ptpl_header_hint), tpl.header, multi = true)
    val hkEt = ptplField(tr(R.string.ptpl_keyword_hint), tpl.headerKw)
    val fEt = ptplField(tr(R.string.ptpl_footer_hint), tpl.footer, multi = true)
    val fkEt = ptplField(tr(R.string.ptpl_keyword_hint), tpl.footerKw)
    val gkEt = ptplField(tr(R.string.ptpl_global_hint), tpl.globalKw)
    val content = column(
        text(tr(if (old == null) R.string.ptpl_new else R.string.ptpl_edit), 20f, true),
        note(tr(R.string.ptpl_series, ModelKind.of(series)?.family ?: series)),
        note(tr(R.string.ptpl_name), 12f), nameEt,
        note(tr(R.string.ptpl_header), 12f), hEt,
        note(tr(R.string.ptpl_header_kw), 12f), hkEt,
        note(tr(R.string.ptpl_footer), 12f), fEt,
        note(tr(R.string.ptpl_footer_kw), 12f), fkEt,
        note(tr(R.string.ptpl_global_kw), 12f), gkEt,
        note(tr(R.string.ptpl_edit_hint), 12f)
    ).apply { setBackgroundColor(BG) }
    val dlg = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(content) })
        .setPositiveButton(tr(R.string.ptpl_save), null)
        .setNegativeButton(tr(R.string.ptpl_cancel), null).show()
    ptplStyle(dlg, BG)
    dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
        val new = PromptTpl(tpl.id, nameEt.text.toString().trim(), hEt.text.toString().trim(), hkEt.text.toString().trim(),
            fEt.text.toString().trim(), fkEt.text.toString().trim(), gkEt.text.toString().trim(), tpl.createdAt, System.currentTimeMillis())
        val err = ptplValidate(series, new)
        if (err != null) {
            val d = AlertDialog.Builder(this).setMessage(err).setPositiveButton("OK", null).show()
            ptplStyle(d)
            return@setOnClickListener
        }
        ptplSave(series, new)
        dlg.dismiss(); after()
    }
}

/** the row on the main screen over the prompt box: [template name] [Configure] [Inject] */
internal fun MainActivity.promptTplRow(promptEt: EditText): LinearLayout {
    val h = px(32)
    var nameTv: TextView? = null
    fun refreshAll() { nameTv?.text = ptplLabel(); highlightPromptKeywords(promptEt); promptRecount?.invoke() }
    fun seg(text: String, size: Float, onTap: () -> Unit): TextView = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(INK); gravity = Gravity.CENTER; setSingleLine()
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; isClickable = true; isFocusable = true
        background = ripple(round(android.graphics.Color.TRANSPARENT, 12), 12)
        setOnClickListener { onTap() }
    }
    fun divider() = View(this).apply { setBackgroundColor(HAIR) }
    nameTv = seg(ptplLabel(), 13f) { promptTemplatePicker(promptEt) { refreshAll() } }
    val cfg = seg(tr(R.string.ptpl_configure), 12f) { promptTemplatesDialog(promptEt) { refreshAll() } }
    val inj = seg(tr(R.string.ptpl_inject), 12f) {
        val series = loraSeries(loraModel)
        val st = ptplState(series)
        val tpl = st.templates.firstOrNull { it.id == st.selected }
        if (tpl == null) { status(tr(R.string.ptpl_none_pick)); return@seg }
        val before = promptEt.text.toString()
        val r = injectPromptTemplate(tpl, before)
        if (!r.addedHeader && !r.addedFooter) { status(tr(R.string.ptpl_inject_none)); return@seg }
        promptEt.setText(r.text); promptEt.setSelection(r.text.length)
        val what = listOfNotNull(if (r.addedHeader) tr(R.string.ptpl_inj_header) else null, if (r.addedFooter) tr(R.string.ptpl_inj_footer) else null).joinToString(tr(R.string.ptpl_list_sep))
        status(tr(R.string.ptpl_injected, what, r.text.length))
    }
    // 三栏按钮组：模板名 50% · 配置 25% · 注入 25%，同一圆角底、中间细分隔线、无额外间距
    return LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = round(FIELD, 12)
        addView(nameTv, LinearLayout.LayoutParams(0, h, 2f))
        addView(divider(), LinearLayout.LayoutParams(px(1), h))
        addView(cfg, LinearLayout.LayoutParams(0, h, 1f))
        addView(divider(), LinearLayout.LayoutParams(px(1), h))
        addView(inj, LinearLayout.LayoutParams(0, h, 1f))
    }
}
