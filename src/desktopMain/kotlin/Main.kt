@file:Suppress("DEPRECATION") // painterResource(String) — Compose resources Res class not generated for single-JVM-target projects
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.configureSwingGlobalsForCompose
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.indagium.edition.EditionService
import com.indagium.singleinstance.DataDirLease
import com.indagium.singleinstance.SingleInstance
import com.indagium.singleinstance.SingleInstanceHandle
import com.indagium.ui.App
import com.indagium.ui.AppState
import com.indagium.ui.DesktopStorage
import com.indagium.ui.applyLinuxFilePickerMode
import com.indagium.ui.configureZstdTempFolder
import com.indagium.ui.horizontalScrollDelta
import com.indagium.ui.isLinuxOs
import com.indagium.ui.isMacOs
import com.indagium.ui.restoredSettingsFromAutosave
import java.awt.AWTEvent
import java.awt.Desktop
import java.awt.EventQueue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Taskbar
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent
import java.io.File
import kotlin.system.exitProcess

@Suppress("LongMethod")
fun main(args: Array<String>) {
    // Compose Desktop on Linux is AWT/Skiko (ComposeWindow is a java.awt.Window) and the bundled
    // JDK has no Wayland backend, so it always needs a real X11/XWayland display. Left unchecked,
    // a headless launch (Flatpak under a Wayland session before the --socket=x11 fix; a .deb or
    // AppImage run over ssh without X forwarding; a systemd/cron context with no DISPLAY) dies
    // deep inside the first composition with a bare java.awt.HeadlessException stack trace from
    // LayoutConfiguration_desktopKt.getGlobalDensity — which tells the user nothing actionable.
    // Fail fast with one clear line instead. This MUST run before anything touches AWT — in
    // particular before Toolkit.getDefaultToolkit() and configureSwingGlobalsForCompose() below,
    // both of which would themselves throw the same opaque HeadlessException.
    //
    // It is safe to run this ABOVE the migration call below despite that call's own "very first
    // statement" comment: this guard never touches disk, it only reads GraphicsEnvironment state
    // and either falls through or exits. So the migration's invariant — nothing creates the new
    // app-data dir before it runs — still holds; a headless launch simply migrates on the next
    // real (non-headless) launch instead.
    failFastIfHeadless()

    // The macOS mirror is a native CAMetalLayer hosted by SwingPanel. Compose's documented interop
    // blending switch is now load-bearing, not merely an experiment: the mirror's default underlay
    // ordering (EmbeddedMirrorMacSurface.underlayRequested, -Dindagium.mirror.underlay, default
    // true) relies on it to make Compose's own layer non-opaque so a punched hole can reveal the
    // native layer beneath. Without it — or under -Dindagium.mirror.underlay=false — the automatic
    // fallback keeps the pre-underlay above-siblings behavior instead.
    configureMacInteropBlendingIfNeeded()

    // This debug-only setup does not touch disk. When both switches are present it installs an
    // explicit, empty directory beneath an approved temporary root so MCP verification cannot
    // restore or modify the user's normal autosave/Recent state. It must stay before migration
    // and every other storage user.
    val debugControlOverridePort = configureDebugStorage()

    // MUST be the very first statement that touches disk after the optional debug-only storage
    // setup above: it is the one-time openLog2 -> Indagium
    // app-data copy (see DesktopStorage.migrateAppDataDir), and it must run before anything creates
    // the new app-data dir on disk. In particular it must precede SingleInstance.acquire below,
    // whose baseDir.mkdirs() would otherwise make the new dir exist-but-unmarked on Linux/Windows,
    // causing the migration to be skipped or half-merged on the *next* launch while the user's
    // real data sits unreachable under the old directory. It must also precede AppState's
    // construction, since AppState's constructor reads autosave.cache synchronously.
    DesktopStorage.migrateAppDataDirIfNeeded()

    // AWT chooses the GTK/X11 FileDialog implementation when it initializes. Restore just this
    // persisted preference before Compose or any FileDialog can touch AWT; AppState later restores
    // the complete session normally. An explicit -Dsun.awt.disableGtkFileDialogs value wins.
    applyLinuxFilePickerMode(restoredSettingsFromAutosave(DesktopStorage.autosaveFile()))

    configureSwingGlobalsForCompose()

    // On Linux, AWT/X11 derives the window's WM_CLASS from the *bottom stack frame's class name*
    // ("MainKt" here) at toolkit construction — sun.awt.X11.XToolkit reads the main class off a
    // Throwable stack trace, so no system property can change it (v1.0.5 shipped a
    // sun.java.command-based attempt; Ubuntu still showed "MainKt" + a gear icon). The only
    // reliable override is writing XToolkit.awtAppClassName by reflection after the toolkit
    // exists and before the first window is created. Requires
    // --add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED (added for Linux builds in
    // build.gradle.kts); if that's missing the set fails and behavior just stays as before.
    // The value must match the StartupWMClass that CI writes into the .deb's .desktop entry
    // (.github/workflows/build.yml), which is how GNOME maps the window back to the launcher.
    applyLinuxWmClassOverrideIfNeeded()

    // Set the macOS Dock icon when running unpackaged (IDE / gradlew desktopRun) — and ONLY
    // then: jpackage-launched apps define jpackage.app-path, and for those the bundle's .icns
    // must stay the single source of truth. Overriding the Dock icon at runtime in packaged
    // builds meant a stale bundled PNG could silently replace the (correct) .icns artwork.
    val isPackaged = System.getProperty("jpackage.app-path") != null
    configureMacDockIconIfNeeded(isPackaged)

    // INDAGIUM_DEBUG_INPUT=1 diagnostic: prints every AWT mouse event's id/button/modifiersEx.
    // Exists to answer one open question empirically — which Java button number(s) X11 delivers
    // horizontal-scroll (core buttons 6/7) as, since XToolkit skips wheel buttons 4/5 when
    // numbering extra buttons and there's no X11 machine to measure this from directly. Run with
    // INDAGIUM_DEBUG_INPUT=1 ./gradlew desktopRun on a real Linux desktop, two-finger swipe
    // horizontally, and read off `button` — that's the constant to set in
    // ui/LinuxHorizontalScroll.kt's HSCROLL_BUTTONS. Left OS-unconditional (not Linux-gated) since
    // it's opt-in via env var and harmless noise anywhere else.
    installDebugInputListenerIfEnabled()

    // Non-null on Linux/Windows: either this process is primary (boundPort != null, real socket
    // bound) or a failed forward degraded it to boundPort == null (still runs normally, just
    // without single-instance behavior this launch). A null return means the file args were handed
    // to an already-running instance, so this process exits here — before application{} builds a
    // composition, hence no window flash.
    //
    // This MUST stay outside application{}: its content lambda is @Composable, so an acquire()
    // there would re-bind the socket and re-take the lock on every recomposition. Worse, the
    // second tryLock() in a JVM that already holds the lock throws OverlappingFileLockException,
    // which acquire() (correctly, for the cross-process case) reads as "someone else is primary" —
    // it would then forward the args to this process's own accept loop, get OK, and exit the app.
    //
    // macOS stays null: LaunchServices already makes the .app single-instance and delivers reopen
    // files through Desktop.setOpenFileHandler below, so there is nothing for this to do there.
    val singleInstance: SingleInstanceHandle? =
        if (isMacOs) null else (SingleInstance.acquire(DesktopStorage.appDataDir(), args) ?: return)

    // The right to write autosave.cache. SingleInstance is skipped on macOS and can degrade elsewhere, so a
    // second process (an IDE run next to the installed app, `open -n`) can share this folder; without the
    // lease the older window's autosave overwrote the newer one's settings. A null lease means another
    // Indagium owns the session: this window then restores normally but never saves (AppState.sessionWritable)
    // and shows a banner. Held until the process ends; the OS drops the lock if it dies. Taken only after the
    // migration and the single-instance step so a forwarded launch (which exits above) never touches it.
    val sessionLease: DataDirLease? = DataDirLease.tryAcquire(DesktopStorage.appDataDir())

    // zstd-jni unpacks its native library on first use (reading Compact/ZIP captures). Give it an
    // app-owned folder: on Windows the loaded DLL can never be deleted from a shared temp dir, and a
    // noexec /tmp on Linux blocks the load. Must precede anything that can touch zstd, i.e. AppState.
    configureZstdTempFolder(File(DesktopStorage.appDataDir(), "native-cache/zstd"))

    // Packaged releases default to Free; development runs to Unlimited. Property/env overrides
    // select an explicit edition. Resolve once, outside application{}.
    val editionService = EditionService().also { it.resolveStartup() }

    try {
        runApplication(args, editionService, singleInstance, debugControlOverridePort, isPackaged, sessionWritable = sessionLease != null)
    } finally {
        sessionLease?.close()
    }
}

@Suppress("LongMethod", "LongParameterList")
private fun runApplication(
    args: Array<String>,
    editionService: EditionService,
    singleInstance: SingleInstanceHandle?,
    debugControlOverridePort: Int?,
    isPackaged: Boolean,
    sessionWritable: Boolean,
) {
    application {
        val windowState = rememberWindowState(size = DpSize(1440.dp, 900.dp))
        val appState = remember {
            AppState(
                restoreOnCreate = true,
                editionService = editionService,
                filterBackupsDir = DesktopStorage.filterBackupsDir(),
                platformDefaultSaveRootDir = DesktopStorage.processDefaultSaveRootDir(),
                sessionWritable = sessionWritable,
            )
        }
        DisposableEffect(appState) {
            val desktop = runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null }.getOrNull()
            if (desktop?.isSupported(Desktop.Action.APP_OPEN_FILE) == true) {
                runCatching {
                    desktop.setOpenFileHandler { event ->
                        appState.openPaths(event.files.filterIsInstance<File>())
                    }
                }
            }
            onDispose {
                if (desktop?.isSupported(Desktop.Action.APP_OPEN_FILE) == true) {
                    runCatching { desktop.setOpenFileHandler(null) }
                }
            }
        }
        DisposableEffect(Unit) {
            val startupFiles = args.map(::File).filter { it.exists() }
            if (startupFiles.isNotEmpty()) appState.openPaths(startupFiles)
            onDispose {}
        }
        // Localhost-only automation control server for MCP/dev use (see debug/ControlServer.kt).
        // AppState owns the actual server instance (see setMcpControlEnabled /
        // startControlServerForThisSessionOnly) — this effect only decides the starting state:
        // INDAGIUM_DEBUG_CONTROL / -Dindagium.debugControl (or the legacy OPENLOG_DEBUG_CONTROL /
        // -Dopenlog.debugControl spelling), if set, wins and force-enables for this run only,
        // without persisting; otherwise the restored/default Settings toggle applies.
        // Packaged builds (packageDmg/packageDeb/packageMsi) set neither and default the setting
        // off, so end users never have this listener running unless they explicitly enable it.
        DisposableEffect(Unit) {
            when {
                debugControlOverridePort != null -> appState.startControlServerForThisSessionOnly(debugControlOverridePort)
                appState.settings.mcpControlEnabled -> appState.setMcpControlEnabled(true, appState.settings.mcpControlPort)
            }
            onDispose { appState.stopControlServerForShutdown() }
        }
        // One-shot startup update check (see update/UpdateChecker.kt, UpdateManager.checkForUpdates).
        DisposableEffect(Unit) {
            maybeAutoCheckForUpdates(appState, isPackaged)
            // Heap watchdog (JMX GC listener), once per process; AppState.close() stops it.
            appState.startHeapPressureMonitoring()
            // Not gated on isPackaged (unlike the update check above) so the "Do you like
            // Indagium?" popup can be exercised with desktopRun too — the sponsor fetch it may
            // trigger only happens once the dialog actually opens.
            appState.supportPromptManager.maybeShowSupportPromptOnStartup()
            appState.setupAssistantManager.maybeShowSetupAssistantOnStartup()
            if (!isPackaged && System.getProperty("indagium.previewRelease") == "true") {
                appState.releaseAnnouncementManager.previewReleaseAnnouncement()
            } else {
                appState.releaseAnnouncementManager.maybeShowReleaseAnnouncementOnStartup()
            }
            onDispose {}
        }
        Window(
            // Autosave is debounced 400ms behind tab/filter/settings changes (see App.kt) — a
            // change made shortly before closing the window would otherwise never get written,
            // since exitApplication() tears down the whole composition (and that pending
            // LaunchedEffect delay along with it) immediately. Flushing synchronously here first
            // guarantees the latest state — including whatever filter was just set — survives.
            onCloseRequest = {
                // A running TCP or script capture finishes first, so its video link is in the autosave.
                appState.finishStreamCaptureForQuit()
                appState.autosaveNow()
                appState.close()
                exitApplication()
            },
            title = "Indagium",
            icon = platformWindowIcon(),
            state = windowState,
        ) {
            // No-ops on a degraded handle (boundPort == null / macOS's null) — safe to call
            // unconditionally. AWT window calls (raiseWindow) are NOT snapshot-safe off-thread the
            // way appState.openPaths is, hence the EventQueue.invokeLater hop for onRaise only.
            if (singleInstance != null) {
                DisposableEffect(Unit) {
                    singleInstance.startAccepting(
                        onOpenFiles = { appState.openPaths(it) },
                        onRaise = { EventQueue.invokeLater { raiseWindow(window) } },
                    )
                    onDispose { singleInstance.close() }
                }
            }
            if (isLinuxOs) {
                DisposableEffect(Unit) {
                    val listener = installLinuxHorizontalScrollBridge(appState)
                    onDispose { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
                }
            }
            App(
                appState,
                onLicenseDeclined = {
                    appState.close()
                    exitApplication()
                },
                onResetAppData = {
                    // deleteAllAppData() has already succeeded. Do not autosave here: the point
                    // of a reset is for the next launch to have no restored session or settings.
                    appState.close(forAppDataReset = true)
                    exitApplication()
                },
                window = window,
            )
        }
    }
}

// Split out from main() to keep it under detekt's cyclomatic-complexity threshold — see the call
// site's comment in main() for why this must run before anything else touches AWT.
private fun failFastIfHeadless() {
    if (GraphicsEnvironment.isHeadless()) {
        System.err.println(
            "Indagium needs a graphical display (X11 or XWayland) and none was found. " +
                "If you're on a remote/VNC/xrdp/x2go session or ran this over ssh, set DISPLAY " +
                "before launching, e.g.: DISPLAY=:0 indagium",
        )
        exitProcess(1)
    }
}

// Split out from main() to keep it under detekt's cyclomatic-complexity threshold — see the call
// site's comment in main() for why this switch is load-bearing for the macOS mirror.
private fun configureMacInteropBlendingIfNeeded() {
    if (System.getProperty("os.name").contains("mac", ignoreCase = true)) {
        if (System.getProperty("compose.interop.blending") == null) {
            System.setProperty("compose.interop.blending", "true")
        }
    }
}

// Split out from main() to keep it under detekt's cyclomatic-complexity threshold — see the call
// site's comment in main() for why WM_CLASS needs this reflection-based override on Linux.
private fun applyLinuxWmClassOverrideIfNeeded() {
    if (System.getProperty("os.name").orEmpty().lowercase().contains("linux")) {
        runCatching {
            Toolkit.getDefaultToolkit()
            val toolkitClass = Class.forName("sun.awt.X11.XToolkit")
            val field = toolkitClass.getDeclaredField("awtAppClassName")
            field.isAccessible = true
            field.set(null, "Indagium")
        }
    }
}

// Split out from main() to keep it under detekt's cyclomatic-complexity threshold — see the call
// site's comment in main() for why this is skipped for packaged builds.
private fun configureMacDockIconIfNeeded(isPackaged: Boolean) {
    if (!isPackaged) {
        runCatching {
            if (Taskbar.isTaskbarSupported()) {
                val taskbar = Taskbar.getTaskbar()
                if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                    val url = Thread.currentThread().contextClassLoader
                        .getResource(platformIconResourceName())
                    if (url != null) taskbar.iconImage = Toolkit.getDefaultToolkit().getImage(url)
                }
            }
        }
    }
}

// Split out from main() to keep it under detekt's cyclomatic-complexity threshold — see the call
// site's comment in main() for what this diagnostic listener is for.
private fun installDebugInputListenerIfEnabled() {
    if (debugInputEnabled()) {
        Toolkit.getDefaultToolkit().addAWTEventListener(
            { event ->
                if (event is MouseEvent) {
                    println("[INDAGIUM_DEBUG_INPUT] id=${event.id} button=${event.button} modifiersEx=${event.modifiersEx}")
                }
            },
            AWTEvent.MOUSE_EVENT_MASK,
        )
    }
}

// Packaged builds only, and only when the user hasn't disabled it (Settings' automatic-update
// toggle) — desktopRun/IDE runs never hit GitHub uninvited. manual = false, so a failed/offline
// check stays silent; Settings' "Check now" still works either way. Split out from main() to keep
// it under detekt's cyclomatic-complexity threshold.
private fun maybeAutoCheckForUpdates(appState: AppState, isPackaged: Boolean) {
    if (isPackaged && appState.settings.autoCheckUpdates) appState.updateManager.checkForUpdates(manual = false)
}

// New spelling first, legacy OPENLOG_DEBUG_INPUT kept working for shells/run-configs that still
// set it. Split out from main() to keep it under detekt's cyclomatic-complexity threshold.
private fun debugInputEnabled(): Boolean =
    (System.getenv("INDAGIUM_DEBUG_INPUT") ?: System.getenv("OPENLOG_DEBUG_INPUT")) == "1"

// Same dual-read rule as debugInputEnabled above, for the MCP control server's port override.
// Split out from main() to keep it under detekt's cyclomatic-complexity threshold.
private fun debugControlPort(): Int? =
    (System.getenv("INDAGIUM_DEBUG_CONTROL") ?: System.getenv("OPENLOG_DEBUG_CONTROL"))?.toIntOrNull()
        ?: (System.getProperty("indagium.debugControl") ?: System.getProperty("openlog.debugControl"))?.toIntOrNull()

private fun configureDebugStorage(): Int? {
    val port = debugControlPort()
    DesktopStorage.installDebugAppDataDirOverride(debugAppDataDirOverridePath(), port != null)
    return port
}

// Deliberately has no legacy spelling: this is a new test-only isolation contract, not a persisted
// setting. DesktopStorage accepts only an empty canonical directory beneath the JVM temporary
// root (or macOS's /private temporary roots), rejects symlinks, and ignores this value entirely
// when debug control is not active.
private fun debugAppDataDirOverridePath(): String? =
    System.getenv("INDAGIUM_DEBUG_APP_DATA_DIR") ?: System.getProperty("indagium.debugAppDataDir")

// On macOS, a JFrame's per-window icon becomes the miniaturized window's Dock image. Leaving it
// unset lets AppKit render the normal live window miniature; the packaged bundle's indagium.icns
// remains the application icon. Windows and Linux still need this image for their taskbar/window
// representation. Keeping the platform branch out of main() also keeps its lifecycle code simple.
@Composable
private fun platformWindowIcon() = if (isMacOs) null else painterResource(platformIconResourceName())

private fun platformIconResourceName(): String =
    if (System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)) {
        "icons/indagium-windows.png"
    } else {
        "icons/indagium.png"
    }

// GNOME/Mutter routinely ignores a bare toFront() under focus-stealing prevention; the brief
// isAlwaysOnTop toggle forces the compositor to actually raise the window. Harmless no-op-ish on
// Windows/KDE, which honor toFront() directly.
private fun raiseWindow(window: ComposeWindow) {
    if (window.extendedState and Frame.ICONIFIED != 0) {
        window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
    }
    window.toFront()
    window.requestFocus()
    window.isAlwaysOnTop = true
    window.isAlwaysOnTop = false
}

// Scroll step per detected button-6/7 press — a reasonable guess at "one wheel-notch equivalent,"
// not measured against a real X11 session. Tune once INDAGIUM_DEBUG_INPUT confirms the actual
// button numbers and event cadence (a single press vs. a press-per-tick repeat while swiping).
private const val HSCROLL_STEP_PX = 60f

// Linux-only bridge for X11 button-6/7 (touchpad horizontal scroll), which XToolkit surfaces as
// ordinary extra-button MOUSE_PRESSED events rather than a wheel event Compose already handles.
// Gated on !autoLogRowWrap the same way the manual-mode horizontal scrollbar itself is (auto-wrap
// has no horizontal scroll position to move), and on hoveredLogPanelKey being non-null so a
// touchpad swipe over, say, the filter panel doesn't scroll whichever log panel was last hovered.
// horizontalScrollDelta (ui/LinuxHorizontalScroll.kt) returning null for every other button makes
// this a safe no-op if HSCROLL_BUTTONS never matches what this machine's X11 actually sends.
private fun installLinuxHorizontalScrollBridge(appState: AppState): AWTEventListener {
    val listener = AWTEventListener { event ->
        if (event !is MouseEvent || event.id != MouseEvent.MOUSE_PRESSED) return@AWTEventListener
        if (appState.settings.autoLogRowWrap) return@AWTEventListener
        val panelKey = appState.hoveredLogPanelKey ?: return@AWTEventListener
        val delta = horizontalScrollDelta(event.button, HSCROLL_STEP_PX) ?: return@AWTEventListener
        // Fires on the EDT (Compose Desktop's main thread), so calling the non-suspend
        // dispatchRawDelta directly is safe — same reasoning as LogViewer's own wheel handling.
        appState.logViewerScrollStateStore.scrollState(panelKey).dispatchRawDelta(delta)
    }
    Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)
    return listener
}
