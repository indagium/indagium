package com.indagium.promo
import java.awt.*
import java.awt.datatransfer.*
import java.awt.image.*
import java.net.URL
/** A private in-memory clipboard: the app's real copy code runs, the Mac's clipboard is never touched. */
class MemClip(private val d: Toolkit) : Toolkit() {
    val clip = Clipboard("promo")
    override fun getSystemClipboard() = clip
    override fun getScreenSize() = d.screenSize
    override fun getScreenResolution() = d.screenResolution
    override fun getColorModel() = d.colorModel
    @Suppress("DEPRECATION") @Deprecated("") override fun getFontList(): Array<String> = d.fontList
    @Suppress("DEPRECATION") @Deprecated("") override fun getFontMetrics(f: Font) = d.getFontMetrics(f)
    override fun sync() = d.sync()
    override fun getImage(f: String) = d.getImage(f)
    override fun getImage(u: URL) = d.getImage(u)
    override fun createImage(f: String) = d.createImage(f)
    override fun createImage(u: URL) = d.createImage(u)
    override fun createImage(p: ImageProducer) = d.createImage(p)
    override fun createImage(b: ByteArray, o: Int, l: Int) = d.createImage(b, o, l)
    override fun prepareImage(i: Image, w: Int, h: Int, o: ImageObserver?) = d.prepareImage(i, w, h, o)
    override fun checkImage(i: Image, w: Int, h: Int, o: ImageObserver?) = d.checkImage(i, w, h, o)
    override fun getPrintJob(f: Frame?, t: String?, p: java.util.Properties?): PrintJob? = null
    override fun beep() = Unit
    override fun getSystemEventQueueImpl(): EventQueue = d.systemEventQueue
    override fun isModalityTypeSupported(m: Dialog.ModalityType) = false
    override fun isModalExclusionTypeSupported(m: Dialog.ModalExclusionType) = false
    override fun mapInputMethodHighlight(h: java.awt.im.InputMethodHighlight): Map<java.awt.font.TextAttribute, *> = emptyMap<java.awt.font.TextAttribute, Any>()
    companion object { fun install(): MemClip { val f = Toolkit::class.java.getDeclaredField("toolkit").apply { isAccessible = true }; return MemClip(Toolkit.getDefaultToolkit()).also { f.set(null, it) } } }
}
