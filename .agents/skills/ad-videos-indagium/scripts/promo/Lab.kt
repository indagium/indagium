@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package com.indagium.promo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import com.indagium.model.*
import com.indagium.testing.model.*
import com.indagium.testing.store.StoreResult
import com.indagium.ui.*
import java.io.File

/** AI tests: the real recorder and run engine, talking to data/lab/adb (an invented phone) and to a scripted model. */
class Lab(val r: Rec, val data: File, name: String) {
    val state = r.state; val dir = File(data, "$name-phone").also { d -> d.deleteRecursively(); File(data, "lab").copyRecursively(d); File(d, "adb").setExecutable(true) }; val live = File(dir, "live")
    fun adb(vararg a: String) { ProcessBuilder(listOf(File(dir, "adb").path) + a).inheritIO().start().waitFor() }
    /** Runs a finger gesture on the phone while frames keep coming. */
    fun phone(vararg a: String) { val t = Thread { adb(*a) }.apply { start() }; while (t.isAlive) r.step(1, 5) }
    fun wait(max: Double, ok: () -> Boolean): Boolean { val t = System.nanoTime(); while (!ok()) { if (System.nanoTime() - t > max * 1e9) { println("!! wait timeout"); return false }; r.step(1, 8) }; return true }
    lateinit var suite: TestSuite; lateinit var case: TestCase
    fun st(id: String, a: String, e: String) = TestStep(id, a, e, retries = 0)
    val goal = "Refreshing the cart must not lose what the shopper added."
    val full = listOf(st("a1", "Open TideCart", "The shop shows its products."), st("a2", "Add the Tide mug to the cart", "The cart button shows 1 item."), st("a3", "Open the cart", "The Tide mug is listed, total \$18."), st("a4", "Pull down to refresh the cart", "The Tide mug is still in the cart."))
    fun setup(port: Int, steps: List<TestStep>, healthy: Boolean) {
        live.deleteRecursively(); live.mkdirs(); File(live, "novideo").writeText(""); if (healthy) File(live, "ok").writeText("")
        state.updateSettings { it.copy(saveRootDir = File(DesktopStorage.appDataDir(), "Indagium").apply { mkdirs() }.path, captureSettings = it.captureSettings.copy(adbPath = File(dir, "adb").path),
            aiProviderProfiles = listOf(AiProviderProfile("demo", "Demo agent", "http://127.0.0.1:$port/v1", "demo", selected = true), AiProviderProfile("judge", "Demo judge", "http://127.0.0.1:$port/v1", "demo"))) }
        state.testLibraryManager.initTestStorage(); r.step(20, 10); val m = state.testLibraryManager
        suite = (m.createTestSuite("Checkout smoke", "The way from the shop to a paid order") as StoreResult.Ok).value; m.updateTestSuite(suite.id) { it.copy(targetPackage = "app.tidecart") }
        fun add(n: String, d: String, s: List<TestStep>) = (m.createTestCase(suite.id, TestCase("", n, d, steps = s)) as StoreResult.Ok).value
        case = add("Cart survives a refresh", goal, steps)
        add("Pay with a saved card", "The order is placed once.", listOf(st("b1", "Open the checkout", "The saved card is selected."), st("b2", "Tap Pay", "The order number is shown.")))
        add("Guest checkout", "No account is needed.", listOf(st("c1", "Choose Continue as guest", "The address form opens.")))
        state.testsView.showSuite(suite.id); state.testsView.expandSuite(suite.id); state.testsView.selectedCaseId = case.id; state.openTestsTab(); r.step(60, 10)
    }
}
class LabStub(val log: File) {
    val lane = java.util.concurrent.atomic.AtomicInteger(); val judge = java.util.concurrent.atomic.AtomicInteger(); val ids = java.util.concurrent.atomic.AtomicInteger()
    val rewrite = """{"steps":[{"action":"Open TideCart","expected":"The shop shows its products.","sourceInputs":[1],"expectedScreenshot":"after-of-input-1"},{"action":"Add the Tide mug to the cart","expected":"The cart button shows 1 item.","sourceInputs":[2],"expectedScreenshot":"after-of-input-2"},{"action":"Open the cart","expected":"The Tide mug is listed, total ${'$'}18.","sourceInputs":[3],"expectedScreenshot":"after-of-input-3"},{"action":"Pull down to refresh the cart","expected":"The Tide mug is still in the cart.","sourceInputs":[4],"expectedScreenshot":"after-of-input-4"}],"notes":""}"""
    fun start(): Int { val s = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0); s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { x -> val body = x.requestBody.readBytes().decodeToString()
            if ("chat/completions" !in x.requestURI.path) { val o = """{"data":[{"id":"demo","object":"model"}]}""".toByteArray(); x.sendResponseHeaders(200, o.size.toLong()); x.responseBody.use { it.write(o) }; return@createContext }
            x.responseHeaders.add("Content-Type", "text/event-stream"); x.sendResponseHeaders(200, 0); val w = x.responseBody; fun ev(d: String) { w.write("data: $d\n\n".toByteArray()); w.flush() }
            fun q(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
            fun call(n: String, args: String) { ev("""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c${ids.incrementAndGet()}","function":{"name":"$n","arguments":${q(args)}}}]}}]}"""); ev("""{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""") }
            fun text(t: String) = t.split(Regex("(?<= )")).forEach { Thread.sleep(6); ev("""{"choices":[{"index":0,"delta":{"content":${q(it)}}}]}""") }
            log.appendText("\n==== " + body.length + " " + body.takeLast(700) + "\n")
            val sv = "submit_verdict"; when { sv in body -> { Thread.sleep(500); val n = judge.getAndIncrement(); val t = listOf("The shop is open and lists its products.", "The cart button changed from 0 to 1.", "The Tide mug is listed and the total is \$18.", "The mug was in the cart before the refresh. Now the screen says the cart is empty.")
                    if (body.takeLast(400).contains("recorded")) text("Done.") else call("submit_verdict", """{"verdict":"${if (n == 3) "fail" else "pass"}","reasoning":"${t.getOrElse(n) { "Done." }}","explanation":"${t.getOrElse(n) { "Done." }}","classification":"${if (n == 3) "app_defect" else "unknown"}"}""") }
                "finish_step" in body -> { Thread.sleep(550); val k = Regex("screenWidth\\W+(\\d+)").findAll(body).lastOrNull()?.groupValues?.get(1)?.toDouble()?.div(1080) ?: 1.0;
                    fun p(x: Int, y: Int) = """{"x":${(x * k).toInt()},"y":${(y * k).toInt()}}"""
                    fun fin(s: String, o: String) = call("finish_step", """{"status":"$s","observation":"$o"}""")
                    when (lane.getAndIncrement()) { 0 -> call("dump_ui_tree", "{}"); 1 -> call("tap", p(270, 1800)); 2 -> call("take_screenshot", "{}"); 3 -> fin("pass", "TideCart is open and shows six products.")
                        4 -> call("tap", p(450, 826)); 5 -> call("take_screenshot", "{}"); 6 -> fin("pass", "The cart button now shows 1.")
                        7 -> call("tap", p(900, 184)); 8 -> call("take_screenshot", "{}"); 9 -> fin("pass", "The cart lists the Tide mug for \$18.")
                        10 -> call("swipe", """{"x1":${(540 * k).toInt()},"y1":${(700 * k).toInt()},"x2":${(540 * k).toInt()},"y2":${(1500 * k).toInt()},"durationMs":350}"""); 11 -> call("take_screenshot", "{}"); 12 -> fin("fail", "After the refresh the screen says: Your cart is empty.")
                        else -> text("The case is over.") } }
                else -> { Thread.sleep(700); text(rewrite) } }
            ev("[DONE]"); w.close() }
        s.start(); return s.address.port }
}

/** The invented phone, drawn beside the app from the same screens its adb hands out. */
fun Lab.stage(): Stage { val pics = listOf("desk", "s0", "s1", "cart", "empty").associateWith { org.jetbrains.skia.Image.makeFromEncoded(File(dir, "$it.png").readBytes()) }
    val px = 1022f; val pw = 236f; val ph = pw * 2400 / 1080; val py = (800 - ph) / 2; fun paint(c: Long) = org.jetbrains.skia.Paint().apply { color = c.toInt(); isAntiAlias = true }
    fun rr(x: Float, y: Float, w: Float, h: Float, r: Float) = org.jetbrains.skia.RRect.makeXYWH(x, y, w, h, r)
    return Stage(1280, 800, 20f, 20f) { c, img -> c.clear(if (System.getProperty("p.theme") == null) 0xFF10131F.toInt() else 0xFFDDE7D9.toInt())
        c.drawRRect(rr(19f, 19f, r.w + 2f, r.h + 2f, 13f), paint(if (System.getProperty("p.theme") == null) 0xFF343B58 else 0xFFB9C9B4)); c.save(); c.clipRRect(rr(20f, 20f, r.w.toFloat(), r.h.toFloat(), 12f), org.jetbrains.skia.ClipMode.INTERSECT, true)
        c.drawImageRect(img, org.jetbrains.skia.Rect.makeWH(img.width.toFloat(), img.height.toFloat()), org.jetbrains.skia.Rect.makeXYWH(20f, 20f, r.w.toFloat(), r.h.toFloat()), org.jetbrains.skia.SamplingMode.LINEAR, null, true); c.restore()
        c.drawRRect(rr(px - 8, py - 8, pw + 16, ph + 16, 34f), paint(if (System.getProperty("p.theme") == null) 0xFF4A5275 else 0xFF1C231E)); val im = pics.getValue(File(live, "state").let { f -> if (f.exists()) f.readText().ifBlank { "desk" } else "desk" })
        c.save(); c.clipRRect(rr(px, py, pw, ph, 26f), org.jetbrains.skia.ClipMode.INTERSECT, true); c.drawImageRect(im, org.jetbrains.skia.Rect.makeWH(1080f, 2400f), org.jetbrains.skia.Rect.makeXYWH(px, py, pw, ph), org.jetbrains.skia.FilterMipmap(org.jetbrains.skia.FilterMode.LINEAR, org.jetbrains.skia.MipmapMode.LINEAR), null, true)
        File(live, "touch").takeIf { it.exists() }?.readText()?.split(" ")?.takeIf { it.size == 4 }?.let { t -> val a = (System.currentTimeMillis() - t[3].toLong()) / 1000f; val sw = t[0] == "swipe"; val d = if (sw) .75f else .55f
            if (a in 0f..d) { val k = pw / 1080; val y = t[2].toFloat() + if (sw) 800 * (a / .35f).coerceAtMost(1f) else 0f; val al = (255 * (1 - (a / d)) * .75f).toInt().toLong() shl 24; c.drawCircle(px + t[1].toFloat() * k, py + y * k, 11f + 9 * a / d, paint(al or 0x28734E)); c.drawCircle(px + t[1].toFloat() * k, py + y * k, 8f, paint(al or 0xFFFFFF)) } }
        c.restore() } }
internal fun Lab.layout(l: TileNode<TestsWorkspaceTileId>, vararg hide: TestsWorkspaceTileId) = state.updateSettings { it.withTestsWorkspaceLayout(sanitizeTestsWorkspaceLayoutState(l, hide.toList(), emptyList(), false)) }
fun labScene(name: String, data: File, r: Rec) { val lab = Lab(r, data, name); val state = r.state; val stub = LabStub(File(data, "lab/stub-$name.txt").apply { delete() }); val T = TestsWorkspaceTileId.entries.associateBy { it.key }
    fun lf(k: String, w: Float = 1f, dp: Float? = null) = TileLeaf(T.getValue(k), w, dp)
    fun col(vararg c: TileNode<TestsWorkspaceTileId>, dp: Float? = null) = TileSplit(TileAxis.COLUMN, c.toList(), sizeDp = dp)
    fun row(vararg c: TileNode<TestsWorkspaceTileId>) = TileSplit(TileAxis.ROW, c.toList())
    r.stage = lab.stage(); val act = arrayOf(T.getValue("library"), T.getValue("activity"))
    com.indagium.video.awaitFfmpegNatives(); if (name == "labcap") System.setProperty("os.name", "Demo")   // from here the app draws the phone's mirror itself instead of in a macOS window
    if (name == "labcap") { var path: Rec.N? = null; lab.live.mkdirs()
        // The save box names the temporary folder of this recording: show only the real end of that path.
        val font = org.jetbrains.skia.Font(org.jetbrains.skia.FontMgr.default.matchFamilyStyle("Menlo", org.jetbrains.skia.FontStyle.NORMAL), 9f)
        r.stage = Stage(r.w, r.h, 0f, 0f) { c, img -> c.drawImageRect(img, org.jetbrains.skia.Rect.makeWH(img.width.toFloat(), img.height.toFloat()), org.jetbrains.skia.Rect.makeWH(r.w.toFloat(), r.h.toFloat()))
            path?.let { q -> val t = q.text.substringAfter("/Indagium/"); val bg = org.jetbrains.skia.Paint().apply { color = if (System.getProperty("p.theme") == "LIGHT") 0xFFFFFFFF.toInt() else 0xFFFDFFFB.toInt() }; c.drawRect(org.jetbrains.skia.Rect.makeXYWH(q.x - 1, q.y - 1, q.w + 2, q.h + 2), bg)
                c.drawString("Indagium/$t", q.x, q.y + 9f, font, org.jetbrains.skia.Paint().apply { color = 0xFF6F7F70.toInt(); isAntiAlias = true }) } }
         state.updateSettings { it.copy(saveRootDir = File(DesktopStorage.appDataDir(), "Indagium").apply { mkdirs() }.path, homeHiddenSections = listOf(HomeSectionId.TESTS, HomeSectionId.DIAGRAMS), homeLayout = TileSplit(TileAxis.ROW, listOf(TileLeaf(HomeSectionId.OPEN, 1f), TileLeaf(HomeSectionId.CAPTURE, 1.15f))), captureSettings = it.captureSettings.copy(adbPath = File(lab.dir, "adb").path, recordVideo = true, markerPostMs = 1500, markerPreMs = 6000)) }
        r.step(140, 15); r.snap("home"); r.roll(700f, 420f); r.step(20, 5); r.snap("device")
                r.tap("Start capture"); r.mark("start"); lab.wait(12.0) { state.tabs.any { !it.isCaptureLauncher && it.logData.size > 1 } }; r.on = false; val tid = state.tabs.last { !it.isCaptureLauncher }.id
        r.deskVideo(); state.updateFilterVisible(false); state.updateAnnotationVisible(true); r.step(150, 15); r.on = true; r.mark("live"); r.snap("live"); r.dump(""); r.step(20, 15)
        fun at(px: Int, py: Int) = Offset(1018f + (px - 540) / 1080f * 235f, 135f + py / 2400f * 523f)
        fun tap(px: Int, py: Int) { val o = at(px, py); r.move(o.x, o.y, 24); r.step(4, 12); r.click(); r.mark("tap"); r.step(46, 16) }
        tap(270, 1800); r.snap("shop"); tap(486, 826); tap(920, 182); r.snap("cart")
        val a = at(540, 700); val b = at(540, 1500); r.move(a.x, a.y, 20); r.step(4, 12); r.down = true; r.ev(PointerEventType.Press); (1..14).forEach { r.cx = b.x; r.cy = a.y + (b.y - a.y) * it / 14; r.ev(PointerEventType.Move); r.step(1, 20) }; r.down = false; r.ev(PointerEventType.Release); r.mark("pull"); r.step(70, 16); r.snap("empty")
        r.tap("Mark issue"); r.mark("marked"); state.updateSettings { val t = it.logViewLayout as TileSplit; it.copy(logViewLayout = t.copy(children = t.children + TileLeaf(LogViewSectionId.NOTES, 1f, 330f)), logViewHidden = it.logViewHidden - LogViewSectionId.NOTES) }; state.updateAnnotationVisible(true); r.step(110, 25); r.snap("marked"); r.dump("")
        r.tap("Save snapshot"); path = r.find("/private/tmp"); r.step(50, 12); r.snap("popover"); if (System.getProperty("p.last") != null) { r.tap("Last N minutes"); r.mark("last"); r.step(2, 5); path = r.find("/private/tmp"); r.step(50, 12); r.snap("last"); r.dump(""); }; if (System.getProperty("p.open") == null) { r.tap("Save ZIP"); r.mark("zip"); r.step(130, 18); r.snap("saved"); r.dump("aved"); return }
        r.find("Save + open")!!.let { r.move(it.cx, it.cy, 26) }; r.step(6); r.click(); r.mark("zip"); r.step(20, 20); val before = state.tabs.map { it.id }.toSet()
        r.on = false; val had = state.tabs.size; lab.wait(25.0) { state.tabs.any { it.id !in before && it.logData.size > 5 } || state.activeTab()!!.id != tid }; path = null; r.step(120, 20)
        repeat(6) { if (r.find("Couldn't play this video") != null) { val x = state.activeTab()!!.id; println("reopening the archive"); val z = File(state.settings.saveRootDir!!).walk().first { it.extension == "zip" }; state.closeTab(x); r.step(20, 20); state.openPaths(listOf(z)); r.step(200, 20) } }
        r.on = true; val t = state.activeTab()!!; println("opened ${t.filename} ${t.logData.size} of $had"); r.mark("opened"); r.snap("opened"); r.dump(""); r.step(20, 10)
        fun go(k: String) { val e = t.logData.last { k in it.msg }; state.navigateToLogLine(t.id, e.id); r.step(20, 14); val q = r.nodes().lastOrNull { k in it.text } ?: return println("!! no $k"); r.move(q.x + 120f, q.y + 8f, 24); r.click(); r.click(); state.seekVideoToLogRow(t.id, e.id); r.mark(k, q); r.step(60, 20); r.snap(k) }
        go("opened, 1 item"); go("changed: 1 item to 0"); r.step(60, 20) }
    else if (name == "labrec") { lab.setup(stub.start(), emptyList(), true); lab.layout(row(col(lf("suites"), lf("library"), lf("activity"), dp = 200f), col(lf("workspace", 1f), lf("execution", 2.7f), lf("details", 1f), lf("evidence", 1f))), *act, T.getValue("details"), T.getValue("evidence")); r.step(40, 8)
        r.snap("case"); r.roll(500f, 420f); r.until(0.5); r.tap("Record"); lab.wait(4.0) { r.find("Demo phone") != null }; r.step(24, 5); r.snap("dialog")
        r.tap("Start recording", frames = 20); r.mark("start"); r.step(20, 10); r.on = false; lab.wait(40.0) { state.testRecordingManager.testStepRecordingSession != null }; r.step(30, 10); r.on = true; r.mark("recording"); r.step(30, 14)
        listOf(listOf("demo-tap", "270", "1800"), listOf("demo-tap", "450", "826"), listOf("demo-tap", "900", "184"), listOf("demo-swipe", "540", "700", "1500")).forEachIndexed { i, a -> lab.phone(*a.toTypedArray()); r.mark("gesture ${i + 1}"); r.step(60, 18); r.snap("g${i + 1}") }
        r.tap("Stop & review"); r.step(60, 15); r.snap("stopped"); r.dump("Rewrite"); println("warnings ${state.testRecordingManager.testStepRecordingSession!!.snapshot.value.warnings}")
        r.cx = 460f; r.cy = 600f; r.ev(androidx.compose.ui.input.pointer.PointerEventType.Move); lab.wait(12.0) { state.testRecordingManager.testStepRecordingSession!!.snapshot.value.pendingSnapshots == 0 }
        r.mark("scroll"); var k = 0; while (k++ < 90 && r.nodes().none { it.text == "Rewrite" && it.cy < 730 }) r.wheel(1, 1.2f); r.step(30, 6); r.snap("ai"); r.tap("Rewrite"); r.mark("rewrite"); lab.wait(15.0) { state.testRecordingManager.testStepRecordingSession!!.snapshot.value.rewriteApplied }; r.mark("rewritten"); r.step(20, 8); r.snap("rewritten"); r.cx = 460f; r.cy = 600f; r.wheel(90, -1.6f); r.step(30, 5); r.mark("top"); r.snap("top"); r.dump("pply")
        r.nodes().first { it.text.startsWith("Apply") }.let { r.move(it.cx, it.cy, 24); r.click() }; r.mark("applied"); r.step(60, 12); r.snap("applied")
        r.on = false; lab.layout(row(col(lf("suites"), lf("library"), lf("activity"), dp = 200f), col(lf("workspace", 1.5f), lf("execution", 1f), lf("details", 1f), lf("evidence", 1f))), *act, T.getValue("execution"), T.getValue("evidence")); r.cx = 470f; r.cy = 560f; r.step(40, 8); r.on = true; r.mark("final"); r.step(120, 4); r.snap("final"); r.dump("") }
    else { val issue = name == "labissue"; lab.setup(stub.start(), lab.full, false); lab.layout(row(col(lf("suites"), lf("library"), lf("activity"), dp = 200f), col(lf("workspace", 1.7f), lf("execution", 1.2f), lf("details", 1f), lf("evidence", 1f))), *act, T.getValue("details"), T.getValue("evidence")); r.step(40, 8)
        r.snap("case"); r.roll(500f, 420f); r.until(0.4); r.tap("Run case"); r.step(50, 12); r.tap("Every step"); r.step(30, 10); r.snap("judge"); r.tap("Start"); r.mark("start"); lab.wait(10.0) { r.find("Open run report") != null && r.find("Starting…") == null }; r.step(10, 5); r.snap("started"); r.dump("run report"); r.tap("Open run report"); r.mark("live")
        r.on = false; lab.layout(row(col(lf("suites"), lf("library"), lf("activity"), dp = 200f), col(lf("workspace", 1.62f), lf("execution", 1f), lf("details", 1f), lf("evidence", 1f))), *act, T.getValue("execution"), T.getValue("evidence")); r.step(6, 2); r.on = true; r.mark("live2")
        var last = ""; val t0 = System.nanoTime(); while (System.nanoTime() - t0 < 32e9) { r.step(1, 12); val q = r.n / 150; if (q.toString() != last) { last = q.toString(); r.snap("t") }; if (r.n % 10 == 0 && r.find("Re-run failed (1)") != null) break }
        r.mark("finished"); r.step(60, 8); r.snap("report"); val f = r.find("Judge: fail")!!; r.move(f.cx, f.cy, 26); r.click(); r.mark("step 4", f); r.step(90, 8); r.snap("step4"); r.dump(if (issue) "Create" else "")
        if (issue) { val b = { r.nodes().firstOrNull { it.text == "Create issue…" } }; r.move(560f, 560f, 20); var k = 0; while (k++ < 160 && (b() == null || b()!!.cy > r.h - 60)) r.wheel(1, 1.2f); r.step(16, 5); r.snap("button"); r.tap("Create issue…"); r.mark("dialog"); r.step(60, 14); r.snap("dialog"); r.dump("")
            r.move(490f, 460f, 14); repeat(30) { r.wheel(1, 1.6f) }; r.step(30, 6); r.mark("mid"); r.snap("mid"); repeat(110) { r.wheel(1, 1.6f) }; r.step(30, 6); r.mark("end"); r.snap("end"); r.tap("Link to case and re-check on next run"); r.mark("linked"); r.step(20, 8); r.snap("linked"); r.tap("Create", nth = -1); r.mark("create"); r.step(90, 20); r.snap("created"); r.dump("ssue"); r.tap("Checkout smoke"); r.step(40, 10); r.snap("suite") } }
}

