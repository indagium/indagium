@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package com.indagium.promo

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.Density
import com.indagium.model.*
import com.indagium.ui.*
import androidx.compose.ui.semantics.*
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/** Pixels per dp. Keep 3 unless the scene runs in real time (then 2). */
val D = System.getProperty("p.d", "3").toFloat()
object Edt : CoroutineDispatcher() { override fun dispatch(context: CoroutineContext, block: Runnable) = SwingUtilities.invokeLater(block) }
fun <T> ui(f: () -> T): T { if (SwingUtilities.isEventDispatchThread()) return f(); var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(f) }; return r!!.getOrThrow() }
fun notes(state: AppState, id: String, after: () -> Unit = {}) {
    val rows = state.tabs.first { it.id == id }.logData.filter { "7F3A" in it.msg }
    state.addLogRefBlock(id, rows.filter { it.tag == "SyncWorker" && "sync started" !in it.msg || "changed" in it.msg }.map { it.id }, "The sync emptied the cart"); after()
    state.addLogRefBlock(id, rows.takeLast(2).map { it.id }, "38 ms later, payment crashed"); after()
    state.addNoteBlock(id, "Fix: keep the local cart while checkout is open."); after()
}
/** One recorded window. Frames are written only while [on] is true; coordinates are dp. */
/** Draws the window onto a larger canvas (dp) before a frame is saved: used to show a phone beside the app. */
class Stage(val w: Int, val h: Int, val x: Float, val y: Float, val draw: (org.jetbrains.skia.Canvas, org.jetbrains.skia.Image) -> Unit)
class Rec(val state: AppState, val out: File, val w: Int, val h: Int) {
    var stage: Stage? = null
    fun jpg(img: org.jetbrains.skia.Image, q: Int): ByteArray { val g = stage ?: return img.encodeToData(EncodedImageFormat.JPEG, q)!!.bytes
        val sf = org.jetbrains.skia.Surface.makeRasterN32Premul((g.w * D).toInt(), (g.h * D).toInt()); sf.canvas.scale(D, D); g.draw(sf.canvas, img); val o = sf.makeImageSnapshot(); return o.encodeToData(EncodedImageFormat.JPEG, q)!!.bytes.also { o.close(); sf.close() } }
    val scene = ui { ImageComposeScene((w * D).toInt(), (h * D).toInt(), Density(D), Edt) { App(state) } }
    var vt = 0L; var on = false; var n = 0
    var cx = w * .7f; var cy = h * .8f; var down = false
    val meta = StringBuilder(); val wall = StringBuilder(); val w0 = System.nanoTime()
    fun until(s: Double, sleep: Long = 0) { val k = (s * 60).toInt(); if (n > k) println("LATE ${n - k} at $s") else step(k - n, sleep) }
    fun roll(x: Float = 470f, y: Float = 600f) { cx = x; cy = y; ev(PointerEventType.Move); step(3); on = true }
    fun step(k: Int = 1, sleep: Long = 0) = repeat(k) {
        vt += 16_666_667L; val img = ui { scene.render(vt) }
        if (on) {
            File(out, "%05d.jpg".format(n)).writeBytes(jpg(img, 93))
            wall.append(if (n == 0) "" else ",").append((System.nanoTime() - w0) / 1_000_000)
            meta.append(if (n == 0) "" else ",").append("[${cx + (stage?.x ?: 0f)},${cy + (stage?.y ?: 0f)},${if (down) 1 else 0}]"); n++
        }
        img.close(); if (sleep > 0) Thread.sleep(sleep)
    }
    fun ev(t: PointerEventType, d: Offset = Offset.Zero, b: PointerButtons = PointerButtons(down)) = ui {
        scene.sendPointerEvent(t, Offset(cx * D, cy * D), d, buttons = b, button = if (t == PointerEventType.Press || t == PointerEventType.Release) PointerButton.Primary else null) }
    fun move(x: Float, y: Float, frames: Int) {
        val sx = cx; val sy = cy
        for (i in 1..frames) { val p = i / frames.toFloat(); val e = p * p * (3 - 2 * p); cx = sx + (x - sx) * e; cy = sy + (y - sy) * e; ev(PointerEventType.Move); step() }
    }
    fun click() { down = true; ev(PointerEventType.Press); step(5); down = false; ev(PointerEventType.Release); step(1) }
    class N(val text: String, val x: Float, val y: Float, val w: Float, val h: Float, val node: SemanticsNode, val field: Boolean) { val cx get() = x + w / 2; val cy get() = y + h / 2 }
    fun nodes(): List<N> = ui { scene.semanticsOwners.flatMap { o -> val l = ArrayList<N>()
        fun go(n: SemanticsNode) { val c = n.config; val t = (c.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()) + (c.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()) + listOfNotNull(c.getOrNull(SemanticsProperties.EditableText)?.text, c.getOrNull(SemanticsProperties.TestTag)?.let { "#$it" })
            val b = n.boundsInWindow; val f = c.contains(SemanticsActions.SetText)
            if ((t.isNotEmpty() || f) && b.width > 0 && b.height > 0) l += N(t.joinToString("|"), b.left / D, b.top / D, b.width / D, b.height / D, n, f); n.children.forEach(::go) }
        go(o.unmergedRootSemanticsNode); l } }
    fun find(t: String, nth: Int = 0) = nodes().filter { n -> n.text.split("|").any { it == t } }.ifEmpty { nodes().filter { t in it.text } }.let { l -> if (nth < 0) l.getOrNull(l.size + nth) else l.getOrNull(nth) }
    fun dump(f: String = "") { nodes().filter { f in it.text }.forEach { println("  ${it.x.toInt()},${it.y.toInt()} ${it.w.toInt()}x${it.h.toInt()} ${if (it.field) "[field] " else ""}${it.text.take(90)}") } }
    fun mark(k: String, n: N? = null) { println("@$k ${this.n} (${"%.2f".format(this.n / 60.0)}s)" + (n?.let { " box ${it.x.toInt()},${it.y.toInt()},${it.w.toInt()},${it.h.toInt()}" } ?: "")) }
    fun tap(t: String, nth: Int = 0, frames: Int = 26, right: Boolean = false, dx: Float? = null): Boolean { val q = find(t, nth) ?: run { println("!! no '$t'"); return false }; move(if (dx != null) q.x + dx else q.cx, q.cy, frames); step(4); mark("tap:$t", q); if (right) rclick() else click(); return true }
    fun rclick() { val b = PointerButtons(isSecondaryPressed = true); ui { scene.sendPointerEvent(PointerEventType.Press, Offset(cx * D, cy * D), buttons = b, button = PointerButton.Secondary) }; down = true; step(4); down = false; ui { scene.sendPointerEvent(PointerEventType.Release, Offset(cx * D, cy * D), buttons = PointerButtons(), button = PointerButton.Secondary) }; step(1) }
    fun type(fld: () -> N?, text: String, per: Int = 4, base: String = "") { text.indices.forEach { i -> val f = fld(); if (f == null) { println("!! no field"); return }; ui { f.node.config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(base + text.take(i + 1))) }; step(per, 4) } }
    fun wheel(k: Int, d: Float) = repeat(k) { ev(PointerEventType.Scroll, Offset(0f, d)); step() }
    var stills = 0
    fun snap(l: String = "") { val img = ui { vt += 16_666_667L; scene.render(vt) }; File(out, "s%02d.jpg".format(stills++)).writeBytes(jpg(img, 80)); img.close(); println("snap ${stills - 1} $l") }
    fun done() { File(out, "meta.json").writeText("{\"n\":$n,\"cursor\":[$meta],\"wall\":[$wall]}"); println("${out.name}: $n frames") }
}

fun main(a: Array<String>) {
    Thread { Thread.sleep(java.lang.Long.getLong("p.max", 60_000L)); println("!! WATCHDOG: over 60 s, split the scene"); Runtime.getRuntime().halt(3) }.apply { isDaemon = true }.start()
    val (dataDir, dataFiles, recDir, name) = a
    DesktopStorage.installDebugAppDataDirOverride(dataDir, true)
    check(DesktopStorage.appDataDir().canonicalPath.startsWith(File(dataDir).canonicalPath)) { "not isolated: ${DesktopStorage.appDataDir()}" }
    val state = AppState(restoreOnCreate = false, autoExportNotes = false)
    state.acceptLicenseAgreement()
    state.updateSettings { it.copy(theme = ThemePreset.valueOf(System.getProperty("p.theme", "TOKYO_NIGHT")), autoCheckUpdates = false, setupAssistantDone = true, autoExportNotes = false, suppressSupportPrompt = true) }
    val out = File(recDir, System.getProperty("p.out", name)).apply { deleteRecursively(); mkdirs() }
    val r = Rec(state, out, Integer.getInteger("p.w", 1280), Integer.getInteger("p.h", 800))
    r.step(5)
    check(scene(name, File(dataFiles), state, r)) { "no scene '$name'" }
    r.done(); exitProcess(0)
}
