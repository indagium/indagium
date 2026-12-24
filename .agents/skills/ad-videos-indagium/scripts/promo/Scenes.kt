@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package com.indagium.promo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import com.indagium.model.*
import com.indagium.ui.*
import com.indagium.ui.holiday.*
import com.indagium.edition.Edition
import java.io.File

fun Rec.open(vararg f: File, rows: Int = 10): List<LogTab> { state.openPaths(f.toList()); val t = System.nanoTime()
    while (f.any { x -> state.tabs.none { it.filename == x.name && it.logData.size >= rows } }) { step(1, 10); check(System.nanoTime() - t < 25e9) { "open timeout ${state.tabs.map { it.filename to it.logData.size }}" } }
    step(20, 10); return f.map { x -> state.tabs.last { it.filename == x.name } } }

/** One branch per scene. Print positions with mark/dump, save a still with snap: the cut list needs them. */
fun scene(name: String, data: File, state: AppState, r: Rec): Boolean {
    val shop = File(data, "shop.log")
    when (name) {
        "labrec", "labrun", "labcap" -> labScene(name, data, r)
        "scroll" -> { r.open(shop, rows = 200000)
            state.applyLogViewPreset(LogViewLayoutPreset.LOG_FOCUS); state.updateAnnotationVisible(false); r.step(60, 5)
            r.cx = 300f; r.cy = 400f; r.ev(PointerEventType.Move); r.on = true
            repeat(270) { r.ev(PointerEventType.Scroll, Offset(0f, 5f)); r.step() }
        }
        "foldlog" -> { r.open(File(data, "upload.log"), rows = 400); state.applyLogViewPreset(LogViewLayoutPreset.LOG_FOCUS); state.updateAnnotationVisible(false); r.step(40, 5); r.roll(300f, 300f); r.wheel(110, 0.9f) }
        "tag" -> { val id = r.open(File(data, "tidecart.log"), rows = 40000)[0].id; r.classic(); state.navigateToLogLine(id, 41000); r.step(60, 8)
            val fld = { r.find("#filter-panel-tags-input") }; fun cnt() = println("  shown " + r.nodes().firstOrNull { "entries" in it.text }?.text)
            fun clear() = ui { fld()!!.node.config[androidx.compose.ui.semantics.SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString("")) }
            r.roll(620f, 520f); r.until(0.3); r.tap("#filter-panel-tags-input", frames = 24, dx = 60f); r.type(fld, "app.tidecart.net", 2); r.step(8, 10); r.snap("cand"); r.dump("candidate")
            val p = r.nodes().first { "package-candidate-0" in it.text }; r.nodes().filter { it.y > p.y - 2 && it.y + it.h < p.y + p.h + 3 && it.x < 340 }.forEach { println("  ${it.x},${it.y} ${it.w} ${it.text}") }
            val plus = r.nodes().first { it.text == "+" && it.cy > p.y && it.cy < p.y + p.h }; r.move(plus.cx, plus.cy, 18); r.click(); r.mark("pkg", p); r.step(30, 10); cnt(); r.until(3.0); r.snap("pkg")
            r.on = false; state.removePkgPrefix(id, "app.tidecart.net"); clear(); state.navigateToLogLine(id, 41000); r.step(60, 8); r.on = true; r.mark("pid start"); r.until(3.2); r.tap("#filter-panel-tags-input", frames = 16, dx = 60f); r.type(fld, "Retry", 3); r.step(8, 10)
            val q = r.nodes().first { "tags-tag-candidate" in it.text }; r.move(q.x + 120, q.cy, 14); r.step(8, 8); r.snap("hover"); val b = r.nodes().first { it.text == "pid" }; r.move(b.cx, b.cy, 14); r.step(6); r.mark("pid btn", b); r.click(); r.step(30, 12); r.snap("popover"); r.dump("tag-process"); r.until(6.2)
            r.tap("#tag-process-add", frames = 26); r.mark("pid added"); r.step(30, 10); cnt(); r.snap("pid"); r.until(8.4) }
        "like" -> { val id = r.open(File(data, "tidecart.log"), rows = 40000)[0].id; r.classic(); state.navigateToLogLine(id, 41000); r.step(60, 8)
            fun cnt() = println("  shown " + r.nodes().firstOrNull { "entries" in it.text }?.text)
            fun like(row: String, k: Int, menu: String, what: String, m: String) { r.rclickRow(row, k); r.mark("menu $m"); r.step(12); val h = r.find(menu)!!; r.mark("item", h); r.move(h.x + 216, h.cy, 22); r.step(16, 5); r.snap("sub"); r.nodes().filter { it.text == what }.lastOrNull()?.let { r.move(it.cx, it.cy, 14); r.click() } ?: println("!! no fly"); r.mark(m); r.step(30, 10); cnt() }
            r.roll(620f, 520f); r.until(0.4); like("ping ok", 0, "Hide messages like this", "ping ok", "hid"); r.until(3.2); r.snap("hid"); r.on = false; state.navigateToLogLine(id, 41000); r.step(30, 8); r.on = true; r.until(3.6)
            like("timeout after", 0, "Show messages like this", "timeout after 3000 ms", "shown"); r.until(7.6); r.snap("end") }
        "find" -> { val id = r.open(File(data, "tidecart.log"), rows = 40000)[0].id; r.classic(); state.toggleUnfiltered(id); state.addPkgPrefix(id, "app.tidecart.payment"); state.openSearch(id); state.setSearchMode(id, SearchMode.TWO_SEARCHES); r.step(60, 10); r.roll(620f, 700f); r.until(0.4)
            "timeout".indices.forEach { state.setSearchQuery(id, "timeout".take(it + 1), SearchScope.UNFILTERED); r.step(4, 10) }; r.step(20, 15); state.searchNext(id, SearchScope.UNFILTERED); r.mark("un"); r.until(2.6)
            "cancelled".indices.forEach { state.setSearchQuery(id, "cancelled".take(it + 1), SearchScope.FILTERED); r.step(4, 10) }; r.step(20, 15); state.searchNext(id, SearchScope.FILTERED); r.mark("fi"); r.until(5.0); r.snap("find"); r.dump("Find in") }
        "share", "edit", "copy" -> { val (p, s) = r.open(shop, File(data, "server.jsonl"), rows = 300); state.activeTabId = p.id; r.classic(230f, 400f)
            while (state.tab(p.id)!!.logData.size < 212480) r.step(1, 10); state.setFilterMode(p.id, FilterMode.KEYWORD); state.setKw(p.id, "7F3A"); state.setFilterMode(s.id, FilterMode.KEYWORD); state.setKw(s.id, "cart 7F3A|replica|/cart/7F3A"); state.upFlt(s.id) { it.copy(kwRegex = true) }
            val host = state.createSharedNote("Empty cart at checkout", listOf(p.id, s.id))!!; fun add(t: LogTab, c: String, f: (LogEntry) -> Boolean) { val x = state.tab(t.id)!!; state.addCapturedLogRef(host, x, x.logData.filter(f).map { it.id }, c, x.filename) }
            fun first() = add(p, "The app wiped the cart") { "7F3A" in it.msg && (it.tag == "SyncWorker" && "started" !in it.msg || "changed" in it.msg) }
            fun second() = add(s, "The server read an old copy") { "read from replica" in it.msg }
            val plain = "Root cause\nThe replica was 3.2 s behind.\nSo the app:\nsynced an empty cart\nwiped the local copy\ncrashed in PaymentService.charge"
            if (name == "share") { r.step(80, 10); r.roll(560f, 520f); r.until(1.0); first(); r.mark("n1"); r.until(2.8, 3); r.snap("a"); r.tap("server.jsonl"); state.activeTabId = s.id; r.step(20, 8); r.until(4.0); second(); r.mark("n2"); r.until(6.0, 3); r.snap("b"); r.dump("hared") }
            if (name == "edit") { state.activeTabId = s.id; state.addNoteBlock(host, plain); r.step(80, 10); r.dump("Open in"); r.snap("n"); r.roll(1100f, 640f); r.until(0.2)
                val pen = r.nodes().filter { it.text == "Open in editor" }.let { l -> l[1] }; r.move(pen.cx, pen.cy, 18); r.mark("pen", pen); r.click(); r.step(40, 6); r.snap("ed"); r.mark("open"); r.dump("eading"); r.dump("annotation-")
                val ed = { r.find("#annotation-markdown-editor")!! }; fun cur() = ed().text.substringBefore("|#")
                fun sel(t: String, fr: Int) { val x = cur(); val a = x.indexOf(t); val line = x.take(a).count { it == '\n' }; val e = ed(); val y = e.y + 10 + line * 21; val col = a - (x.lastIndexOf('\n', a - 1) + 1); val lines = t.count { it == '\n' }; val x0 = e.x + 2 + col * 6.6f; val last = t.substringAfterLast('\n').length
                    r.move(x0, y, 12); r.down = true; r.mark("sel $t"); for (i in 1..fr) { val q = i / fr.toFloat(); ui { ed().node.config[androidx.compose.ui.semantics.SemanticsActions.SetSelection].action!!.invoke(a, a + (t.length * q).toInt(), true) }; r.cx = x0 + ((if (lines > 0) last else t.length) * 6.6f) * q; r.cy = y + lines * 21 * q; r.step(1) }; r.down = false; r.step(4) }
                sel("Root cause", 10); r.tap("Heading", frames = 14); r.step(8); r.snap("menu"); r.dump("H2"); r.tap("H2", frames = 10); r.mark("h"); r.step(10)
                sel("The replica was 3.2 s behind.", 14); r.tap("B", frames = 14); r.mark("bold"); r.step(10)
                sel("synced an empty cart\nwiped the local copy\ncrashed in PaymentService.charge", 16); r.tap("• List", frames = 16); r.mark("list"); r.step(10)
                sel("PaymentService.charge", 12); r.tap("Code", frames = 16); r.mark("code"); r.step(20); r.snap("done"); println(cur())
                val pv = r.nodes().last { it.text == "Preview" && it.y > 100 && it.x < 900 }; r.move(pv.cx, pv.cy, 20); r.click(); r.mark("preview tab", pv); r.step(80); r.snap("pv"); r.tap("Save note", frames = 24); r.mark("saved"); r.step(60); r.snap("saved") }
            if (name == "copy") { first(); second(); state.addNoteBlock(host, "## Root cause\n**The replica was 3.2 s behind.**\nSo the app:\n- synced an empty cart\n- wiped the local copy\n- crashed in `PaymentService.charge`"); state.activeTabId = s.id; r.step(80, 10); r.roll(1000f, 500f); r.until(0.3)
                r.tap("Preview", frames = 20); r.mark("prev"); r.step(60, 8); r.until(2.2); r.snap("p"); val c = r.nodes().filter { it.text == "▾" }.minBy { it.y + (if (it.y < 60 || it.x > 1000) 9999 else 0) }; r.move(c.cx, c.cy, 24); r.click(); r.mark("menu", c); r.step(24, 6); r.snap("m"); val mc = MemClip.install(); r.tap("Jira Cloud"); r.mark("jira"); r.step(40, 6); println("  clip ${mc.clip.availableDataFlavors.size} " + r.nodes().filter { "Cop" in it.text }.map { it.text }); r.until(5.6); r.snap("j") } }
        "cases" -> { r.seedCases(); val id = r.open(shop, rows = 200000)[0].id; r.classic(); state.navigateToLogLine(id, 171301); r.step(40, 8); r.roll(800f, 400f); r.until(0.2); r.tap("Search past analyses"); r.step(20, 10)
            val q = "empty cart sync"; q.indices.forEach { state.caseLibraryManager.updateCaseLibraryQuery(q.take(it + 1)); r.step(3, 12) }; r.mark("q"); r.step(60, 12); r.snap("q"); r.dump("mpty cart"); r.until(4.0) }
        "zip" -> { state.openPaths(listOf(File(data, "bugreport-tidecart.zip"))); r.step(150, 15); r.roll(520f, 650f); r.until(0.3); listOf("logcat-previous.txt", "FS/data/anr/anr_2026-06-18.txt", "logcat.txt").forEach { r.tap(it, frames = 20); r.step(6) }; r.until(2.4); r.tap("Open selected"); r.step(3); r.deskVideo(); r.step(60, 20); state.updateVideoPanelVisible(true); r.deskVideo(); state.tabs.firstOrNull { it.filename.endsWith("logcat.txt") }?.let { state.activeTabId = it.id }; r.step(30, 20); r.until(7.0); r.snap("opened"); println(state.tabs.map { it.filename }) }
        "cap" -> { r.capSetup(); r.deskVideo(); val tid = state.startScriptCaptureTab("shop")!!; r.step(10, 10); r.roll(640f, 500f); val t0 = System.nanoTime(); while (System.nanoTime() - t0 < 12.4e9) r.step(); r.mark("end live"); r.snap("live")
            r.tap("Stop"); r.step(60, 25); r.mark("stopped"); r.snap("stopped"); r.tap("Save ZIP"); r.step(50, 25); r.mark("zip"); r.snap("zip"); r.tap("Save Compact"); r.step(80, 25); r.mark("ind"); r.snap("ind")
            val fs = File(state.settings.saveRootDir!!, "saved-captures").listFiles()!!; fs.forEach { println("file ${it.name} ${it.length()}"); it.copyTo(File(data, "cap/saved." + it.extension), true) } }
        "open" -> { r.deskVideo(); state.openPaths(listOf(File(data, "cap/saved.zip"))); r.step(120, 25); state.updateVideoPanelVisible(true); r.deskVideo(); r.step(20, 20); val t = state.activeTab()!!; println("${t.filename} ${t.logData.size}")
            fun go(k: String, at: Double) { val e = t.logData.first { k in it.msg }; r.until(at - 1.0, 10); state.navigateToLogLine(t.id, e.id); r.step(14, 14); val q = r.nodes().firstOrNull { k in it.text } ?: return println("no $k"); r.move(q.x + 230f, q.y + 9f, 22); r.click(); r.click(); state.seekVideoToLogRow(t.id, e.id); r.mark(k, q); r.step(30, 20); r.snap(k) }
            r.roll(); go("item added, Sea", 1.2); go("pay tapped", 3.0); go("changed: 3", 5.0); r.until(6.6, 10); t.logData.first { "FATAL" in it.msg }.let { state.navigateToLogLine(t.id, it.id); state.seekVideoToLogRow(t.id, it.id + 9) }; r.mark("fatal"); r.until(9.0, 10); r.dump("ideo") }
        "ai" -> { val id = r.open(shop, rows = 200000)[0].id; val port = AiStub(state, id).start(); r.aiSetup(port); r.deskAi(); state.navigateToLogLine(id, 171301); r.step(60, 10); r.dump("#voice"); r.dump("#ai"); com.indagium.voice.VoiceInputControllerFactory.line = "Why did the payment crash?"; r.roll(600f, 500f)
            r.until(0.4); r.tap("#voice-input", frames = 30); r.mark("rec"); r.until(3.0, 10); r.snap("rec"); r.tap("#voice-input", frames = 4); r.step(40, 15); r.mark("said"); r.snap("said"); r.until(4.5); r.tap("Send"); r.mark("sent"); while (r.n < 60 * 14) { r.step(1, 6); if (r.n % 60 == 0) r.snap("t${r.n / 60}") }; r.dump("#ai") }
        "mcp" -> { val id = r.open(shop, rows = 200000)[0].id; r.classic(250f, 400f); state.setFilterMode(id, FilterMode.KEYWORD); state.navigateToLogLine(id, 171301); state.startControlServerForThisSessionOnly(47923); r.step(100, 20); r.roll(700f, 640f); r.until(1.0)
            println(mcp(state, "/filter", """{"tabId":"$id","kwText":"7F3A"}""").take(60)); r.mark("filter"); r.step(20, 10); r.until(2.5)
            val rows = state.tab(id)!!.logData.filter { "7F3A" in it.msg && it.id > 171200 && (it.tag == "SyncWorker" || "changed" in it.msg) }.map { it.id }; println(mcp(state, "/annotations/log", """{"tabId":"$id","lineIds":$rows,"caption":"The sync emptied the cart"}""").take(60)); r.mark("note"); r.step(20, 10); r.until(4.0)
            println(mcp(state, "/annotations/note", """{"tabId":"$id","text":"**Fix:** skip the sync while checkout is open."}""").take(60)); r.mark("text"); r.step(20, 10); r.until(6.0); r.snap("end") }
        "issue" -> { val id = r.open(shop, rows = 200000)[0].id; while (state.tab(id)!!.analysis.stackTraceGroups.isEmpty()) r.step(1, 10); r.classic(330f, 290f); state.toggleLogViewTileCollapsed(LogViewSectionId.ISSUES); r.step(60, 8); r.snap("a"); r.dump("FATAL"); r.roll(620f, 560f); r.step(20)
            val q = r.nodes().first { "FATAL" in it.text && it.x < 330 }; r.move(q.x + 90, q.cy, 40); r.step(6); r.mark("crash", q); r.click(); r.step(60, 8); r.snap("b"); r.dump("FATAL") }
        "stack" -> { val id = r.open(shop, rows = 200000)[0].id; while (state.tab(id)!!.analysis.stackTraceGroups.isEmpty()) r.step(1, 10); r.classic(230f, 280f); state.navigateToLogLine(id, 171301); r.step(60, 8); r.roll(700f, 640f); r.step(13)
            val q = r.nodes().first { "FATAL" in it.text }; r.snap("a"); r.move(257f, q.cy, 34); r.step(5); r.mark("chev", q); r.click(); r.step(120, 3); r.snap("b"); r.dump("nothing to charge"); r.dump("IllegalState"); r.dump("CheckoutScreen") }
        "cart" -> { val id = r.open(shop, rows = 200000)[0].id; r.classic(300f, 280f); state.setFilterMode(id, FilterMode.KEYWORD); state.navigateToLogLine(id, 171301); r.step(90, 6); r.roll(700f, 640f); r.step(20); r.snap("a")
            "7F3A".indices.forEach { i -> state.setKw(id, "7F3A".take(i + 1)); r.mark("typed ${i + 1}"); r.step(10, 25) }; r.step(30, 10); r.cx = 600f; r.cy = 400f; repeat(10) { r.ev(PointerEventType.Scroll, Offset(0f, -4f)); r.step(1) }; r.step(330 - r.n); r.snap("b"); r.dump("7F3A") }
        "diagram" -> { val id = r.open(shop, rows = 200000)[0].id; val rows = state.tab(id)!!.logData.filter { "7F3A" in it.msg && it.id > 171200 && it.tag != "AndroidRuntime" && it.tag != "Checkout" }; val sid = state.seq3Sessions.begin(id, rows.map { it.id }.toSet())!!
            state.seq3Sessions.updateTitle(sid, "Empty cart at checkout"); r.step(90, 10); r.roll(1200f, 780f); r.step(12); r.snap("a")
            fun doc() = state.seq3Sessions.sessions.first { it.id == sid }.document
            fun life(t: String) = doc().lifelines.first { t in it.tagIds }.id
            listOf("server returned" to null, "overwriting" to "Cart", "changed" to null, "reading" to "Cart", "nothing" to null).forEach { (k, to) -> val m = doc().messages.first { k in it.labelTemplate }; state.seq3Sessions.applyCommand(sid, if (to == null) com.indagium.diagram3.Seq3Command.GuidedSelfCall(m.id) else com.indagium.diagram3.Seq3Command.GuidedTarget(m.id, life(to))); r.mark(k); r.step(15, 4) }
            r.step(120); r.snap("b"); r.dump("overwriting") }
        "diagwalk" -> { val id = r.open(shop, rows = 200000)[0].id; r.classic(230f, 280f); state.updateAnnotationVisible(false); state.setFilterMode(id, FilterMode.KEYWORD); state.setKw(id, "7F3A"); r.step(80, 10)
            val rows = state.tab(id)!!.logData.filter { "7F3A" in it.msg && it.id > 171200 && it.tag != "AndroidRuntime" && it.tag != "Checkout" }; state.navigateToLogLine(id, rows[2].id); r.step(60, 10); r.roll(640f, 560f); r.step(20, 8); r.snap("log")
            val f = r.nodes().last { "nothing to charge" in it.text }; r.move(f.x + 120, f.y + 9, 26); state.setSelectedRows(id, rows.map { it.id }); r.mark("selected", f); r.step(40, 8); r.snap("selected"); r.rclick(); r.step(24, 12); r.snap("menu"); r.dump("iagram")
            r.tap("Sequence diagram…"); r.mark("open"); r.step(20, 25); val sid = state.seq3Sessions.sessions.last().id; state.seq3Sessions.updateTitle(sid, "Empty cart at checkout"); r.step(60, 12); r.snap("workspace")
            r.tap("Fix these →"); r.mark("fix"); r.step(40, 10); r.snap("guided"); r.dump("")
            repeat(4) { k -> val m = r.nodes(); val reading = m.any { "reading items" in it.text && it.y < 200 }
                if (reading) { r.nodes().filter { it.text == "Cart" }.minByOrNull { it.y }?.let { r.move(it.cx, it.cy, 18); r.click(); r.step(12, 8) }; r.tap("Set target & next ⏎", frames = 18) } else r.tap("Make it a self-call", frames = 18)
                r.mark("fixed ${k + 1} $reading"); r.step(26, 10); r.snap("fixed$k") }
            r.step(40, 8); r.snap("done"); r.tap("Copy"); r.step(16, 8); r.find("Mermaid source")?.let { r.move(it.cx, it.cy, 22) }; r.mark("copy"); r.step(70, 8); r.snap("copy"); r.dump("source") }
        "fold" -> { val t = r.open(File(data, "upload.log"), rows = 400)[0]; r.classic(250f, 280f); state.toggleLogViewTileCollapsed(LogViewSectionId.SEQUENCES); r.step(60, 8); r.roll(560f, 300f); repeat(110) { r.wheel(1, 0.9f) }; repeat(20) { r.wheel(1, -30f) }; r.mark("seq")
            state.addSequence(t.id, "batch \\d+ start", true, androidx.compose.ui.graphics.Color(0xFF7C5CFF), "Upload", "batch \\d+ done", true, "Upload"); r.step(80, 8); r.mark("folded"); r.snap("folded"); println("  headers " + r.nodes().count { "#log-row" in it.text }); r.wheel(100, 0.6f); r.step(30); r.snap("scrolled"); r.dump("batch 27")
            val q = r.nodes().first { "batch 27 start" in it.text }; r.move(277f, q.cy, 34); r.step(6); r.mark("open", q); r.click(); r.step(30); r.wheel(24, 0.75f); r.step(100); r.snap("open"); r.dump("no space") }
        "notes" -> { val id = r.open(shop, rows = 200000)[0].id; r.classic(230f, 420f); state.setFilterMode(id, FilterMode.KEYWORD); state.setKw(id, "7F3A"); r.step(80, 8); r.roll(620f, 640f); r.step(30); notes(state, id) { println("note @${r.n}"); r.step(40, 3) }; r.step(330 - r.n); r.snap("end") }
        "special" -> { val id = r.open(shop, rows = 200000)[0].id; state.applyLogViewPreset(LogViewLayoutPreset.CLASSIC); state.updateAnnotationVisible(true); notes(state, id); state.navigateToLogLine(id, 171301); r.step(60, 10)
            val pk = System.getProperty("p.packs").split(","); r.cx = 9999f
            pk.forEach { x -> val (nm, f) = x.split(":"); state.updateSettings { it.copy(holiday = it.holiday.copy(mode = HolidayMode.ALWAYS, pack = HolidayPack.valueOf(nm), lightness = if (x.endsWith("LIGHT")) HolidayLightness.LIGHT else HolidayLightness.DARK)) }; r.on = false; r.step(60, 1); r.on = true; r.mark(nm); r.step(f.toInt()) } }
        "themes" -> { val id = r.open(shop, rows = 200000)[0].id; while (state.tab(id)!!.analysis.stackTraceGroups.isEmpty()) r.step(1, 10)
            state.applyLogViewPreset(LogViewLayoutPreset.CLASSIC); state.updateAnnotationVisible(true)
            notes(state, id)
            state.navigateToLogLine(id, 171301); state.expandAll(id); r.step(60, 8); r.on = true
            listOf("TOKYO_NIGHT", "LIGHT", "DRACULA", "WARM_PAPER", "DEEP_CURRENT", "NORD_LIGHT", "GRUVBOX", "SAGE_PAPER", "SOLARIZED_DARK", "ROSE_PAPER", "DARK_GITHUB", "AQUARIUM_MIST", "TERMINAL_DARK", "CATPPUCCIN_LATTE", "GRAPHITE_DIM", "WAVE_FOAM", "INK_PAPER", "TIDEPOOL_LIGHT", "LIGHT_PRO", "LIGHT_CONTRAST").forEach { t ->
                state.updateSettings { it.copy(theme = ThemePreset.valueOf(t)) }; r.step(15)
            }
        }
        "custom" -> { val id = r.open(shop, rows = 200000)[0].id; while (state.tab(id)!!.analysis.stackTraceGroups.isEmpty()) r.step(1, 10)
            state.applyLogViewPreset(LogViewLayoutPreset.CLASSIC); state.updateAnnotationVisible(true)
            notes(state, id)
            state.openPaths(listOf(File(data, "upload.log"))); while (state.tabs.size < 2 || state.tabs.last().logData.size < 400) r.step(1, 10)
            state.activeTabId = id; state.navigateToLogLine(id, 171301); r.step(60, 8); r.on = true; r.step(30)
            fun mark(l: String, f: () -> Unit) { println("$l @${r.n}"); f(); r.step(60, 3) }
            mark("tabs pill") { state.updateSettings { it.copy(tabStripStyle = TabStripStyle.PILL) } }
            mark("tabs raised") { state.updateSettings { it.copy(tabStripStyle = TabStripStyle.RAISED) } }
            mark("tabs left") { state.updateSettings { it.copy(tabStripPosition = TabStripPosition.LEFT, verticalTabBarWidthDp = 150f) } }
            mark("tabs bottom") { state.updateSettings { it.copy(tabStripPosition = TabStripPosition.BOTTOM) } }
            mark("tabs top") { state.updateSettings { it.copy(tabStripPosition = TabStripPosition.TOP) } }
            mark("font 16") { state.updateSettings { it.copy(fontSize = 16) } }
            mark("font 12 round") { state.updateSettings { it.copy(fontSize = 12, shapeStyle = ShapeStyle.ROUND) } }
            mark("layout analysis") { state.updateSettings { it.copy(shapeStyle = ShapeStyle.THEME) }; state.applyLogViewPreset(LogViewLayoutPreset.ANALYSIS) }
            mark("layout top") { state.applyLogViewPreset(LogViewLayoutPreset.FILTERS_ON_TOP) }
            mark("highlighters") {
                state.applyLogViewPreset(LogViewLayoutPreset.CLASSIC); state.updateAnnotationVisible(true)
                state.addHl(id, "PowerManagerService", false, androidx.compose.ui.graphics.Color(0xFFFFC24B), true)
                state.addHl(id, "Analytics", false, androidx.compose.ui.graphics.Color(0xFF2EE6C5), true)
                state.addHl(id, "WifiService", false, androidx.compose.ui.graphics.Color(0xFFFF6FB5), true)
            }
        }
        // Still pictures for the website: one frame per marked state.
        "looks" -> { val id = r.open(shop, rows = 200000)[0].id; while (state.tab(id)!!.analysis.stackTraceGroups.isEmpty()) r.step(1, 10); r.classic(230f, 300f); notes(state, id); state.navigateToLogLine(id, 171301); state.expandAll(id); r.step(60, 8); r.cx = 9999f; r.on = true
            System.getProperty("p.looks").split(",").forEach { t -> r.on = false; state.updateSettings { it.copy(theme = ThemePreset.valueOf(t)) }; r.step(10, 5); state.navigateToLogLine(id, 171301); r.step(50, 5); r.mark(t); r.on = true; r.step(1); r.on = false } }
        // Stills of what can be changed besides the theme: panels, tabs and corners, text size.
        "mylook" -> { val id = r.open(shop, rows = 200000)[0].id; while (state.tab(id)!!.analysis.stackTraceGroups.isEmpty()) r.step(1, 10); notes(state, id); listOf("upload.log", "server.jsonl").forEach { f -> state.openPaths(listOf(File(data, f))); val t = System.nanoTime(); while (System.nanoTime() - t < 4e9.toLong() && state.tabs.last().filename != f) r.step(1, 10); r.step(20, 20) }; println(state.tabs.map { it.filename + " " + it.logData.size })
            state.activeTabId = id; r.classic(230f, 300f); state.navigateToLogLine(id, 171301); state.expandAll(id); r.step(60, 8); r.cx = 9999f
            fun shot(l: String) { state.navigateToLogLine(id, 171301); r.step(70, 6); r.on = true; r.mark(l); r.step(1); r.on = false }
            state.updateSettings { it.copy(theme = ThemePreset.NORD_LIGHT, tabStripPosition = TabStripPosition.LEFT, verticalTabBarWidthDp = 170f) }; r.classic(230f, 260f); shot("panels")
            state.updateSettings { it.copy(theme = ThemePreset.DRACULA, tabStripPosition = TabStripPosition.TOP, tabStripStyle = TabStripStyle.PILL, shapeStyle = ShapeStyle.ROUND) }; r.classic(230f, 300f); state.updateAnnotationVisible(true); shot("tabs")
            state.updateSettings { it.copy(theme = ThemePreset.WARM_PAPER, tabStripStyle = TabStripStyle.entries.first(), shapeStyle = ShapeStyle.THEME, fontSize = 17) }; r.classic(230f, 300f); shot("text") }
        "dlt" -> { val id = r.open(File(data, "hub.dlt"), rows = 100000)[0].id; r.classic(230f, 300f); val x = state.tab(id)!!; println("rows ${x.logData.size} ${x.logData.first()}"); println(x.logData.map { it.tag }.distinct()); val hit = x.logData.first { "restarting it" in it.msg }
            fun shot(l: String) { r.step(40, 8); r.cx = 9999f; r.on = true; r.mark(l); r.step(1); r.on = false; r.dump("entries") }
            val beats = x.logData.filter { "missed" in it.msg || "restarting" in it.msg }.map { it.id }; state.addLogRefBlock(id, beats, "The map stopped answering"); state.addLogRefBlock(id, x.logData.filter { "tile cache" in it.msg && it.id < hit.id }.map { it.id }, "First sign: the tile cache is full"); state.addNoteBlock(id, "Fix: free the oldest tiles before the cache is full.")
            state.addHl(id, "missed", false, androidx.compose.ui.graphics.Color(0xFFFFC24B), true); state.setFilterMode(id, FilterMode.KEYWORD); state.setKw(id, "heartbeat|tile cache|restarting|surface NAVI|NAVI started"); state.upFlt(id) { it.copy(kwRegex = true) }; r.step(90, 10); state.navigateToLogLine(id, hit.id); shot("story")
            state.setKw(id, ""); state.setFilterMode(id, FilterMode.TAGS); x.logData.map { it.tag }.distinct().filter { "WDOG" in it || "MAP" in it || "COMP" in it }.forEach { state.toggleTag(id, it) }; r.step(90, 10); state.navigateToLogLine(id, hit.id); shot("tags")
            state.toggleUnfiltered(id); r.step(30, 8); state.navigateToLogLine(id, hit.id); shot("split"); r.dump("TAG") }
        "json" -> { val id = r.open(File(data, "orders.jsonl"), rows = 12000)[0].id; r.classic(230f, 300f); state.setFilterMode(id, FilterMode.KEYWORD); println(state.tab(id)!!.logData.first()); r.step(60, 8); r.cx = 9999f; r.on = true; r.mark("all"); r.step(1); r.on = false
            val m = state.tab(id)!!.logData.filter { "8042" in (it.msg + it.recordMetadata) }; val k = m.filter { it.id > 9000 }; state.addLogRefBlock(id, k.filter { "K71" in it.msg || "duplicate" in it.msg }.map { it.id }, "The retry used the same payment key"); state.addNoteBlock(id, "Charged once. The second attempt was blocked."); state.setKw(id, "8042"); r.step(90, 8); state.navigateToLogLine(id, k.first { "timed out" in it.msg }.id); r.step(30, 5); r.on = true; r.mark("order"); r.step(1); r.on = false; r.dump("entries"); r.dump("8042") }
        "anr" -> { val id = r.open(File(data, "anr.log"), rows = 3000)[0].id; r.classic(300f, 300f); state.toggleLogViewTileCollapsed(LogViewSectionId.ISSUES); r.step(80, 8); val l = state.tab(id)!!.logData; val hit = l.first { "ANR in app" in it.msg }; val key = l.filter { "cart lock" in it.msg || "Long monitor" in it.msg }
            state.addLogRefBlock(id, key.map { it.id }, "The sync held the cart lock"); state.addNoteBlock(id, "Fix: upload a copy, outside the lock."); state.addHl(id, "cart lock", false, androidx.compose.ui.graphics.Color(0xFFFFC24B), false); state.navigateToLogLine(id, hit.id); r.step(60, 8); r.cx = 9999f; r.on = true; r.mark("anr"); r.step(1); r.on = false; r.dump("ANR")
            state.setFilterMode(id, FilterMode.KEYWORD); state.setKw(id, "cart lock|Long monitor|ANR in|Reason|Skipped"); state.upFlt(id) { it.copy(kwRegex = true) }; state.navigateToLogLine(id, hit.id); r.step(60, 8); r.on = true; r.mark("anr filtered"); r.step(1); r.on = false }
        else -> return false
    }
    return true
}
fun Rec.rclickRow(t: String, k: Int = 3) { val l = nodes().filter { t in it.text && it.y > 100 }; val q = l.getOrNull(k) ?: l.firstOrNull() ?: run { println("no row $t"); return }; println("row ${q.x},${q.y} ${q.w}x${q.h} ${q.text.take(60)}"); move(q.x + 120f, q.cy, 20); rclick() }

fun mcp(state: AppState, path: String, body: String?): String { val b = java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:47923$path")).header("Authorization", "Bearer ${state.controlServerToken()}").header("Content-Type", "application/json")
    val q = if (body == null) b.GET() else b.POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)); return java.net.http.HttpClient.newHttpClient().send(q.build(), java.net.http.HttpResponse.BodyHandlers.ofString()).let { "${it.statusCode()} ${it.body()}" } }
fun Rec.capSetup() { val c = File(System.getProperty("p.data"), "cap"); state.updateSettings { it.copy(saveRootDir = File(DesktopStorage.appDataDir(), "Indagium").apply { mkdirs() }.path,
    scriptCaptureConfigurations = listOf(com.indagium.capture.ScriptCaptureConfiguration("shop", "TideCart", com.indagium.capture.CaptureScript(File(c, "shop_log.py").path, "/usr/bin/python3"))),
    scriptVideoConfigurations = listOf(com.indagium.capture.ScriptVideoConfiguration("vid", "Screen", com.indagium.capture.CaptureScript(File(c, "screen.sh").path))), selectedScriptVideoId = "vid") } }
fun Rec.seedCases() {
    val dir = File(DesktopStorage.appDataDir(), "Indagium/analysis").apply { mkdirs() }; state.updateSettings { it.copy(saveRootDir = dir.parentFile.path) }
    listOf(listOf("Empty cart after a background sync", "Cart is empty after a background sync", "The sync wrote an empty cart over the local one. Fix: skip the sync while checkout is open.", "SyncWorker: server returned 0 items", "Cart: changed: 2 items to 0"),
        listOf("Payment timeout on weak Wi-Fi", "Payment times out on weak Wi-Fi", "Three retries, then the charge is cancelled. Fix: keep the payment pending.", "Payment: charge cancelled, no response", "Http: POST /v2/checkout failed: timeout"),
        listOf("Login loop after token expiry", "Login loops after the token expires", "The refresh token was read before it was saved.", "Auth: token expired", "Auth: refresh failed, no token"),
        listOf("Photo upload stops, disk full", "Photo upload stops at batch 27", "The write cache filled the disk.", "Disk: write cache is full", "Upload: batch 27 failed, no space left"),
        listOf("Old price in the cart", "Old price in the cart", "The price cache was not cleared after the sale ended.", "Cart: price refresh skipped", "PriceCache: hit, age 7200 s")).forEachIndexed { i, c ->
        val f = File(dir.parentFile, "${c[0]}.log"); f.writeText((0..20).joinToString("\n") { k -> val m = if (k == 10) c[3] else if (k == 11) c[4] else "Main: tick $k"; "05-%02d 10:12:%02d.120  4100  4100 W %s".format(3 + i * 4, k, m) } + "\n")
        val t = open(f)[0]; state.setIssueDescription(t.id, c[1]); state.addLogRefBlock(t.id, state.tab(t.id)!!.logData.drop(10).take(2).map { it.id }, c[1]); state.addNoteBlock(t.id, c[2]); println("saved " + state.saveAnnotationsTo(t.id, File(dir, "${c[0]}.md"))); step(3, 5); state.closeTab(t.id) }
    println(dir.list()?.toList()) }
class AiStub(val state: AppState, val tab: String) {
    var k = 0
    fun start(): Int { val s = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0); s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { x -> val body = x.requestBody.readBytes().decodeToString(); if ("chat/completions" !in x.requestURI.path) { val o = """{"data":[{"id":"demo","object":"model"}]}""".toByteArray(); x.sendResponseHeaders(200, o.size.toLong()); x.responseBody.use { it.write(o) }; return@createContext }
            x.responseHeaders.add("Content-Type", "text/event-stream"); x.sendResponseHeaders(200, 0); val w = x.responseBody; fun ev(d: String) { w.write("data: $d\n\n".toByteArray()); w.flush() }
            fun q(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
            fun call(n: String, args: String) { Thread.sleep(350); ev("""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c$k","function":{"name":"$n","arguments":${q(args)}}}]}}]}"""); ev("""{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""") }
            val rows = state.tab(tab)!!.logData.filter { "7F3A" in it.msg && it.id > 171200 }
            when (k++) { 0 -> call("get_crash_sites", """{"tabId":"$tab"}"""); 1 -> call("set_filter", """{"tabId":"$tab","kwText":"7F3A"}"""); 2 -> call("get_visible_lines", """{"tabId":"$tab","limit":20,"compact":true}""")
                3 -> call("add_log_note", """{"tabId":"$tab","lineIds":${rows.filter { it.tag == "SyncWorker" || "changed" in it.msg }.map { it.id }},"caption":"The sync emptied the cart"}""")
                else -> "**The cart was empty when payment ran.**\n\n1. A background sync got **0 items** from the server.\n2. It overwrote the local cart: `3 items to 0`.\n3. 38 ms later, `PaymentService.charge` crashed.\n\n**Fix:** skip the sync while checkout is open. I saved the evidence to Notes.".split(Regex("(?<= )")).forEach { Thread.sleep(28); ev("""{"choices":[{"index":0,"delta":{"content":${q(it)}}}]}""") } }
            ev("[DONE]"); w.close() }
        s.start(); return s.address.port }
}

fun Rec.aiSetup(port: Int) { state.updateSettings { it.copy(aiProviderProfiles = listOf(AiProviderProfile("demo", "Demo model", "http://127.0.0.1:$port/v1", "demo", selected = true))) } }

/** The arrangement the ads use: filters left (Tags and Message rules open), Original above the log, notes right. */
fun Rec.classic(left: Float = 330f, right: Float = 290f) { state.applyLogViewPreset(LogViewLayoutPreset.CLASSIC); state.updateVideoPanelVisible(false); state.updateAnnotationVisible(true)
    listOf(LogViewSectionId.LOG_COMPOSITION, LogViewSectionId.HIGHLIGHTERS, LogViewSectionId.LOG_LEVEL, LogViewSectionId.SEQUENCES, LogViewSectionId.ISSUES, LogViewSectionId.SAVED_FILTERS).forEach { if (!state.isLogViewTileCollapsed(it)) state.toggleLogViewTileCollapsed(it) }
    state.updateSettings { val t = (it.logViewLayout ?: classicLogViewLayout(LogViewLegacySizes())) as TileSplit; val c = t.children; fun w(n: TileNode<LogViewSectionId>, d: Float) = if (n is TileSplit) n.copy(sizeDp = d) else (n as TileLeaf).copy(sizeDp = d)
        it.copy(logViewLayout = t.copy(children = listOf(w(c.first(), left)) + c.drop(1).dropLast(1) + w(c.last(), right)), logViewHidden = it.logViewHidden + LogViewSectionId.MESSAGE_DETAILS + LogViewSectionId.DIAGRAMS) } }
fun Rec.deskVideo() { classic(230f, 310f); state.updateAnnotationVisible(false); state.updateVideoPanelVisible(true)
    state.updateSettings { val t = it.logViewLayout as TileSplit; it.copy(logViewLayout = t.copy(children = t.children.dropLast(1) + TileLeaf(LogViewSectionId.VIDEO, 1f, 310f)), logViewHidden = (it.logViewHidden + LogViewSectionId.NOTES + LogViewSectionId.AI + LogViewSectionId.DIAGRAMS).distinct()) }; if (System.getProperty("p.nofilter") != null) state.updateFilterVisible(false) }
fun Rec.deskAi() { classic(230f, 430f); state.updateAnnotationVisible(false); state.showLogViewTile(LogViewSectionId.AI) }
