package io.github.rnjnkr.tizentubebridge

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

/**
 * AccessibilityService that redirects Google Assistant / deep-link launches of the
 * official YouTube TV client to TizenTube Cobalt.
 *
 * Flow:
 *  1. Tail `logcat ActivityTaskManager:I` (system buffer) for START lines targeting
 *     official YouTube.
 *  2. On a hit, read the unredacted dat= URL from `dumpsys activity starter` (falling back
 *     to a matching record in `dumpsys activity activities`); never guess a stale one.
 *  3. Wait for YouTube's ShellActivity -> MainActivity hop (slow on a cold start), then
 *     launch TizenTube Cobalt with ACTION_VIEW + that URL so it lands on top.
 *  4. Meanwhile a [LaunchOverlay] card covers the screen from detection until TizenTube's
 *     window is in front, hiding the brief moment official YouTube is visible.
 *
 * Official YouTube is left in RAM: on this TV killBackgroundProcesses is refused for it
 * (a system app), and it drops to a cached process that Android reclaims as needed.
 * It must stay enabled: when disabled, the Assistant sends you to the Play Store instead.
 *
 * Requires these granted via adb (they cannot be granted through the UI):
 *   adb shell pm grant io.github.rnjnkr.tizentubebridge android.permission.READ_LOGS
 *   adb shell pm grant io.github.rnjnkr.tizentubebridge android.permission.DUMP
 *   adb shell pm grant io.github.rnjnkr.tizentubebridge android.permission.PACKAGE_USAGE_STATS
 * and the service enabled under Settings > Accessibility.
 */
class YouTubeInterceptorService : AccessibilityService() {

    companion object {
        private const val OFFICIAL_YT = LaunchParsing.OFFICIAL_YT
        private const val TIZEN_PKG = "io.gh.reisxd.tizentube.cobalt"
        private const val TIZEN_ACTIVITY = "dev.cobalt.app.MainActivity"

        /** Google Assistant on Google TV; its "play"/"search" launches always end up in TizenTube. */
        private const val ASSISTANT_PKG = "com.google.android.katniss"

        /** Stands in for a URL when TizenTube should just be opened (no link to hand over). */
        private const val TIZEN_HOME = "tizentube:home"

        /** START lines within this window of a launch are treated as that launch's own hops. */
        private const val DEBOUNCE_MS = 5000L

        /**
         * Max wait for YouTube's ShellActivity -> MainActivity hop before redirecting anyway.
         * The hop takes ~20ms when YouTube is warm but over a second on a cold start, and if it
         * lands after our redirect YouTube ends up on top of TizenTube.
         */
        private const val HOP_TIMEOUT_MS = 3000L

        /** Small delay after the hop's START line so our launch lands on top of it. */
        private const val HOP_SETTLE_MS = 50L

        /** How long after a redirect official YouTube's playback is stopped if it starts. */
        private const val YT_GUARD_MS = 15_000L

        /** When to check which activity is in front and whether playback started. */
        private const val FOREGROUND_CHECK_MS = 3_500L

        /**
         * Max time the launch overlay stays up after redirecting to a non-playback page (home or
         * search), in case TizenTube was already in front and no window change is reported.
         */
        private const val OVERLAY_AFTER_REDIRECT_MS = 2_500L

        /**
         * Hard cap for the launch overlay while waiting for playback to start (covers cold starts
         * and a 3.5s check + 3s CLEAR_TASK reload).
         */
        private const val PLAYBACK_OVERLAY_CAP_MS = 10_000L

        /** Hard cap for the overlay after the recovery CLEAR_TOP re-dispatch (~4.3s typical start). */
        private const val RECOVERY_OVERLAY_CAP_MS = 6_000L

        /**
         * Wait after `FLAG_ACTIVITY_CLEAR_TASK` reloads Cobalt's web app (~2.3s) before sending
         * the deep-link `CLEAR_TOP` intent so it lands on the freshly un-wedged page.
         */
        private const val RECOVERY_DEEPLINK_DELAY_MS = 3_000L

        /** Ignore MediaSession playback callbacks right after redirect (may belong to the prior video). */
        private const val MIN_PLAYBACK_REVEAL_DELAY_MS = 400L

        /** The resumed (foreground) activity in `dumpsys activity activities`. */
        private val RESUMED_ACTIVITY: Pattern =
            Pattern.compile("(?:mResumedActivity|topResumedActivity|ResumedActivity)[=:] ActivityRecord\\{\\S+ u\\d+ (\\S+)")

    }

    @Volatile private var running = false
    private var logcatThread: Thread? = null
    @Volatile private var logcatProcess: Process? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Uptime of the last new launch; only touched on the logcat watcher thread. */
    private var lastLaunchAt = 0L
    private val launchSeq = AtomicInteger()

    private enum class LaunchSource { LOGCAT, ACCESSIBILITY }

    /**
     * One YouTube launch being redirected. The redirect fires once both the URL lookup has
     * finished and YouTube's ShellActivity -> MainActivity hop has been seen, whichever
     * comes last. Only touched on the main thread.
     */
    private class Launch(val id: Int, var hopSeen: Boolean, val fromLogcat: Boolean) {
        var url: String? = null
        var title: String? = null
        var awaitingPlayback = false
        var redirected = false
        var redirectedAt = 0L
        var hopTimeout: Runnable? = null
    }

    private var current: Launch? = null

    /** Last non-self package seen in TYPE_WINDOW_STATE_CHANGED; main thread only. */
    private var lastWindowPackage: String? = null

    private val overlay by lazy { LaunchOverlay(this, TIZEN_PKG) }
    private val pins by lazy { PinStore(this) }

    private val assistantUid: Int? by lazy {
        try {
            packageManager.getPackageUid(ASSISTANT_PKG, 0)
        } catch (e: Exception) {
            EventLog.w("$ASSISTANT_PKG not found; unreadable Assistant links won't fall back to TizenTube")
            null
        }
    }

    private val sessionManager by lazy { getSystemService(MediaSessionManager::class.java) }
    private val listenerComponent by lazy { ComponentName(this, MediaListenerService::class.java) }
    private var sessionsListenerRegistered = false

    /** Uptime until which official YouTube's playback is stopped; main thread only. */
    private var guardUntil = 0L
    private val guardedCallbacks = mutableMapOf<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private var tizenWatched: Triple<Int, MediaController, MediaController.Callback>? = null
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        controllers?.let {
            stopYouTubeIn(it, "YouTube session became active")
            checkTizenPlaybackIn(it)
        }
    }

    /** Android 13+ restricts READ_LOGS in logcat; use AccessibilityEvent instead. */
    private val useAccessibilityDetection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    override fun onServiceConnected() {
        super.onServiceConnected()
        EventLog.init(this)
        // Load (or create) pins.txt now so a bad edit shows up in the log before it's needed.
        Thread({ pins.lookup("") }, "pins-load").start()
        if (useAccessibilityDetection) {
            EventLog.i("Service connected; using accessibility watcher (Android ${Build.VERSION.RELEASE})")
        } else {
            EventLog.i("Service connected; starting logcat watcher")
            startLogcatWatcher()
        }
    }

    private fun startLogcatWatcher() {
        if (running) return
        running = true
        logcatThread = Thread {
            while (running) {
                try {
                    // Start from "now" so we skip the backlog without clearing the device log.
                    val since = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

                    // ActivityTaskManager START lines are written to the system buffer.
                    val proc = Runtime.getRuntime().exec(
                        arrayOf(
                            "logcat", "-b", "system", "-b", "main", "-v", "brief", "-T", since,
                            "ActivityTaskManager:I", "*:S"
                        )
                    )
                    logcatProcess = proc

                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (running) {
                            val l = reader.readLine() ?: break
                            if (LaunchParsing.isYouTubeStart(l)) {
                                EventLog.i("Detected YouTube launch (logcat): $l")
                                mainHandler.post { onStartDetected(LaunchSource.LOGCAT, l, null, fromKatnissHint = false) }
                            }
                        }
                    }
                } catch (e: Exception) {
                    EventLog.e("logcat watcher error", e)
                }
                // Stream ended but we're still alive: back off, then restart.
                if (running) {
                    try {
                        Thread.sleep(1000L)
                    } catch (ie: InterruptedException) {
                        break
                    }
                }
            }
            EventLog.i("logcat watcher stopped")
        }.apply {
            isDaemon = true
            name = "yt-logcat-watcher"
            start()
        }
    }

    /** Called on the main thread when a launch is detected via logcat or AccessibilityEvent. */
    private fun onStartDetected(
        source: LaunchSource,
        startLine: String?,
        className: String?,
        fromKatnissHint: Boolean
    ) {
        // YouTube's ShellActivity trampolines into MainActivity, producing a second START / window
        // event. Treat it as part of the launch we're handling: don't re-read dumpsys (it can pick
        // up a stale intent from an older YouTube task), just make sure TizenTube ends up on top.
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchAt < DEBOUNCE_MS) {
            if (source == LaunchSource.ACCESSIBILITY && current?.fromLogcat == true) return
            onFollowUpStart(source, className)
            return
        }
        lastLaunchAt = now
        val id = launchSeq.incrementAndGet()
        val fromLogcat = source == LaunchSource.LOGCAT
        val viaShell = if (fromLogcat) {
            startLine!!.contains("ShellActivity")
        } else {
            EventLog.i("Detected YouTube launch (accessibility): $className")
            className?.contains("ShellActivity") == true
        }
        // Only deep links (a dat= URL: "play …", "search for …") get redirected; "open YouTube"
        // and opening it from the launcher carry no link and are left alone.
        val isDeepLinkFromLogcat = fromLogcat && startLine!!.contains(" dat=")
        val fromAssistantFromLogcat = fromLogcat &&
            LaunchParsing.startUid(startLine!!).let { it != null && it == assistantUid }

        beginLaunch(
            id,
            viaShell,
            showOverlayImmediately = isDeepLinkFromLogcat || fromKatnissHint,
            fromLogcat = fromLogcat
        )

        // dumpsys takes 200-400 ms on this TV. Run it off the main/watcher thread so the hop
        // event is seen as soon as it arrives rather than queued behind the lookup.
        Thread({
            val url: String?
            val raw: String?
            if (fromLogcat) {
                raw = if (isDeepLinkFromLogcat) extractUrlFromDumpsys(startLine!!, null) else null
                url = resolveRedirectUrl(raw, isDeepLinkFromLogcat, fromAssistantFromLogcat)
            } else {
                val starterDump = try {
                    dumpsys("starter")
                } catch (e: Exception) {
                    EventLog.e("dumpsys starter failed", e)
                    ""
                }
                raw = extractUrlFromDumpsys(null, starterDump)
                val isDeepLink = raw != null || LaunchParsing.starterHasDat(starterDump)
                val fromAssistant = LaunchParsing.starterIsFromPackage(starterDump, ASSISTANT_PKG)
                url = resolveRedirectUrl(raw, isDeepLink, fromAssistant)
            }
            val title = raw?.let { LaunchParsing.spokenTitle(it) }
            mainHandler.post { onUrlResolved(id, url, title) }
        }, "yt-url-lookup").start()
    }

    private fun resolveRedirectUrl(raw: String?, isDeepLink: Boolean, fromAssistant: Boolean): String? = when {
        raw != null -> applyPin(raw)
        // The Assistant asked for something but its link is unreadable (e.g. the launcher's
        // wake-up reset overwrote it): TizenTube is still where the user wants to be.
        isDeepLink && fromAssistant -> {
            EventLog.i("Assistant link unreadable; opening TizenTube's home screen instead")
            TIZEN_HOME
        }
        else -> null
    }

    private fun beginLaunch(id: Int, viaShell: Boolean, showOverlayImmediately: Boolean, fromLogcat: Boolean) {
        current?.hopTimeout?.let { mainHandler.removeCallbacks(it) }
        if (showOverlayImmediately) overlay.show()
        // Only a ShellActivity launch hops; anything else can redirect as soon as the URL is known.
        val launch = Launch(id, hopSeen = !viaShell, fromLogcat = fromLogcat)
        current = launch
        if (viaShell) {
            EventLog.i("Waiting for YouTube's ShellActivity hop before redirecting")
            val timeout = Runnable {
                if (!launch.hopSeen) {
                    EventLog.w("No YouTube hop within ${HOP_TIMEOUT_MS}ms; redirecting anyway")
                    launch.hopSeen = true
                    maybeRedirect(launch)
                }
            }
            launch.hopTimeout = timeout
            mainHandler.postDelayed(timeout, HOP_TIMEOUT_MS)
        }
    }

    private fun onFollowUpStart(source: LaunchSource, className: String?) {
        val launch = current ?: return
        when {
            !launch.hopSeen -> {
                if (source == LaunchSource.ACCESSIBILITY && className?.contains("ShellActivity") == true) return
                EventLog.i("YouTube hop detected")
                launch.hopSeen = true
                maybeRedirect(launch)
            }
            launch.redirected -> {
                if (source == LaunchSource.ACCESSIBILITY &&
                    SystemClock.uptimeMillis() - launch.redirectedAt < 500L
                ) {
                    return
                }
                // YouTube came to the front again after we redirected (e.g. a hop that arrived
                // after the timeout): put TizenTube back on top.
                val url = launch.url ?: return
                EventLog.i("YouTube came to front again; redirecting on top of it")
                mainHandler.postDelayed({ redirectTo(url, launch.id) }, HOP_SETTLE_MS)
            }
            // Otherwise the hop was already seen and the URL lookup is still running;
            // maybeRedirect fires when it lands.
        }
    }

    private fun onUrlResolved(id: Int, url: String?, title: String?) {
        val launch = current ?: return
        if (launch.id != id) return
        if (url == null) {
            launch.hopTimeout?.let { mainHandler.removeCallbacks(it) }
            EventLog.i("Nothing to redirect; leaving YouTube alone")
            overlay.hide("no redirect")
            return
        }
        if (!overlay.isShowing) overlay.show()
        title?.let { overlay.setTitle(it) }
        launch.url = url
        launch.title = title
        maybeRedirect(launch)
    }

    private fun maybeRedirect(launch: Launch) {
        val url = launch.url
        if (launch.redirected || url == null || !launch.hopSeen) return
        launch.redirected = true
        launch.redirectedAt = SystemClock.uptimeMillis()
        launch.hopTimeout?.let { mainHandler.removeCallbacks(it) }
        mainHandler.postDelayed({ redirectTo(url, launch.id) }, HOP_SETTLE_MS)
    }

    /**
     * Finds the URL of the launch described by [startLine]. The YouTube task keeps older
     * intents around (its root intent is whatever first opened it), so only an intent that
     * provably belongs to this launch is used; otherwise we return null and let YouTube play
     * rather than redirect to a stale video.
     */
    private fun extractUrlFromDumpsys(startLine: String?, preloadedStarterDump: String?): String? {
        return try {
            // 1. The activity starter's most recent start keeps its full intent even after the
            //    ShellActivity trampoline finishes. At detection time that is this launch (or its
            //    own trampoline hop); only trusted if it targeted official YouTube.
            val starterDump = preloadedStarterDump ?: dumpsys("starter")
            LaunchParsing.starterUrl(starterDump)?.let { return it }

            // 2. The launched activity's own record, while it is still alive. dumpsys may add
            //    flags of its own, so this only matches when they happen to be unchanged.
            if (startLine != null) {
                val wantFlg = LaunchParsing.startFlags(startLine)
                val wantCmp = LaunchParsing.startComponent(startLine)
                if (wantFlg != null && wantCmp != null) {
                    LaunchParsing.activityRecordUrl(dumpsys("activities"), wantFlg, wantCmp)?.let {
                        EventLog.i("Starter record unusable; using matching activity record")
                        return it
                    }
                }
                EventLog.w("Could not find this launch's intent (flg=$wantFlg cmp=$wantCmp); not redirecting")
            }
            null
        } catch (e: Exception) {
            EventLog.e("dumpsys read failed", e)
            null
        }
    }

    /** Swaps in a pinned URL when the Assistant's heard query (`vq`) is listed in pins.txt. */
    private fun applyPin(url: String): String {
        val vq = LaunchParsing.queryParameter(url, "vq") ?: return url
        val pinned = pins.lookup(vq) ?: return url
        EventLog.i("Pinned query \"$vq\" -> $pinned (Assistant sent $url)")
        return pinned
    }

    private fun dumpsys(section: String): String {
        val proc = Runtime.getRuntime().exec(arrayOf("dumpsys", "activity", section))
        val output = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
        proc.waitFor()
        return output
    }

    private fun redirectTo(url: String, launchId: Int, isRecovery: Boolean = false) {
        val intent = if (url == TIZEN_HOME) {
            EventLog.i("Opening TizenTube")
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                component = ComponentName(TIZEN_PKG, TIZEN_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            EventLog.i(if (isRecovery) "Relaunching TizenTube fresh: $url" else "Redirecting to TizenTube: $url")
            Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse(url)
                component = ComponentName(TIZEN_PKG, TIZEN_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        val isPlayback = url != TIZEN_HOME && LaunchParsing.isPlaybackUrl(url)
        mainHandler.post {
            val launch = current?.takeIf { it.id == launchId }
            launch?.redirectedAt = SystemClock.uptimeMillis()
            launch?.awaitingPlayback = isPlayback
            stopTizenWatch()
            try {
                startActivity(intent)
                val capMs = when {
                    !isPlayback -> OVERLAY_AFTER_REDIRECT_MS
                    isRecovery -> RECOVERY_OVERLAY_CAP_MS
                    else -> PLAYBACK_OVERLAY_CAP_MS
                }
                overlay.hideWithin(capMs)
            } catch (e: Exception) {
                EventLog.e("Failed to launch TizenTube", e)
                launch?.awaitingPlayback = false
                overlay.hide("launch failed")
            }
            startYouTubeGuard(watchTizen = isPlayback)
            mainHandler.postDelayed({ checkForegroundAndPlayback(launchId, url, isRecovery) }, FOREGROUND_CHECK_MS)
        }
    }

    /**
     * Records which activity is in front 5s after a redirect, and if TizenTube is in front for a
     * playback URL without an active playing/buffering/paused MediaSession, relaunches it fresh
     * to recover from a stuck black screen.
     */
    private fun checkForegroundAndPlayback(launchId: Int, url: String, isRecovery: Boolean) {
        Thread({
            val top = try {
                RESUMED_ACTIVITY.matcher(dumpsys("activities")).let { if (it.find()) it.group(1) else "none" }
            } catch (e: Exception) {
                "unknown ($e)"
            }
            EventLog.i("Foreground ${FOREGROUND_CHECK_MS / 1000}s after redirect: $top")
            if (!isRecovery && LaunchParsing.isPlaybackUrl(url) && top.startsWith("$TIZEN_PKG/")) {
                mainHandler.post { recoverIfStuck(launchId, url) }
            }
        }, "yt-foreground-check").start()
    }

    private fun recoverIfStuck(launchId: Int, url: String) {
        val launch = current ?: return
        if (launch.id != launchId || !launch.awaitingPlayback) return
        val hasPlayback = try {
            sessionManager.getActiveSessions(listenerComponent).any { controller ->
                controller.packageName == TIZEN_PKG &&
                    isPlayingOrBuffering(controller.playbackState?.state)
            }
        } catch (_: SecurityException) {
            return
        }
        if (hasPlayback) {
            launch.awaitingPlayback = false
            overlay.revealSoon()
            stopTizenWatch()
            return
        }
        EventLog.w("TizenTube in foreground with no playback ${FOREGROUND_CHECK_MS / 1000}s after redirect; reloading Cobalt and re-dispatching")
        overlay.show()
        launch.title?.let { overlay.setTitle(it) }
        overlay.hideWithin(PLAYBACK_OVERLAY_CAP_MS)
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    data = Uri.parse(url)
                    component = ComponentName(TIZEN_PKG, TIZEN_ACTIVITY)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            )
        } catch (e: Exception) {
            EventLog.e("Failed to reload TizenTube for recovery", e)
            launch.awaitingPlayback = false
            overlay.hide("recovery failed")
            return
        }
        mainHandler.postDelayed({
            val active = current ?: return@postDelayed
            if (active.id == launchId && active.awaitingPlayback) {
                redirectTo(url, launchId, isRecovery = true)
            }
        }, RECOVERY_DEEPLINK_DELAY_MS)
    }

    /**
     * For [YT_GUARD_MS] after a redirect, stop official YouTube's playback whenever its media
     * session shows up or starts playing. If YouTube got far enough to start the video in the
     * background, the TV's Cast service otherwise pulls YouTube back in front of TizenTube.
     * Also watches TizenTube's media session when [watchTizen] is true so the launch overlay can
     * fade out as soon as playback starts. Needs notification-listener access for [MediaListenerService].
     */
    private fun startYouTubeGuard(watchTizen: Boolean = false) {
        guardUntil = SystemClock.uptimeMillis() + YT_GUARD_MS
        mainHandler.removeCallbacks(endGuard)
        mainHandler.postDelayed(endGuard, YT_GUARD_MS)
        try {
            if (!sessionsListenerRegistered) {
                sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, mainHandler)
                sessionsListenerRegistered = true
            }
            val sessions = sessionManager.getActiveSessions(listenerComponent)
            stopYouTubeIn(sessions, "YouTube session already active")
            if (watchTizen) checkTizenPlaybackIn(sessions)
        } catch (e: SecurityException) {
            EventLog.w("No notification-listener access; can't stop YouTube playback")
        }
    }

    private val endGuard = Runnable {
        for ((controller, callback) in guardedCallbacks.values) controller.unregisterCallback(callback)
        guardedCallbacks.clear()
        stopTizenWatch()
    }

    private fun stopTizenWatch() {
        tizenWatched?.let { (_, controller, callback) ->
            try {
                controller.unregisterCallback(callback)
            } catch (_: Exception) {
            }
        }
        tizenWatched = null
    }

    private fun checkTizenPlaybackIn(controllers: List<MediaController>) {
        val launch = current ?: return
        if (!launch.awaitingPlayback) return
        val controller = controllers.firstOrNull { it.packageName == TIZEN_PKG } ?: return
        if (isPlayingOrBuffering(controller.playbackState?.state) &&
            SystemClock.uptimeMillis() - launch.redirectedAt >= MIN_PLAYBACK_REVEAL_DELAY_MS
        ) {
            revealOnPlayback(launch)
            return
        }
        if (tizenWatched?.first == launch.id && tizenWatched?.second?.sessionToken == controller.sessionToken) return
        stopTizenWatch()
        val launchId = launch.id
        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                val active = current ?: return
                if (active.id != launchId || !active.awaitingPlayback) return
                if (isPlayingOrBuffering(state?.state) &&
                    SystemClock.uptimeMillis() - active.redirectedAt >= MIN_PLAYBACK_REVEAL_DELAY_MS
                ) {
                    revealOnPlayback(active)
                }
            }
        }
        controller.registerCallback(callback, mainHandler)
        tizenWatched = Triple(launchId, controller, callback)
    }

    private fun revealOnPlayback(launch: Launch) {
        launch.awaitingPlayback = false
        overlay.revealSoon()
        stopTizenWatch()
    }

    private fun isPlayingOrBuffering(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

    private fun stopYouTubeIn(controllers: List<MediaController>, why: String) {
        if (SystemClock.uptimeMillis() > guardUntil) return
        for (controller in controllers) {
            if (controller.packageName != OFFICIAL_YT) continue
            if (controller.sessionToken !in guardedCallbacks) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        val s = state?.state
                        if (s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING) {
                            stopYouTube(controller, "YouTube started playing")
                        }
                    }
                }
                controller.registerCallback(callback, mainHandler)
                guardedCallbacks[controller.sessionToken] = controller to callback
            }
            stopYouTube(controller, why)
        }
    }

    private fun stopYouTube(controller: MediaController, why: String) {
        if (SystemClock.uptimeMillis() > guardUntil) return
        val state = controller.playbackState?.state
        if (state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_NONE) return
        EventLog.i("Stopping official YouTube playback ($why, state=$state)")
        controller.transportControls.stop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        when (pkg) {
            TIZEN_PKG -> {
                if (current?.redirected == true && current?.awaitingPlayback == false && overlay.isShowing) {
                    overlay.revealSoon()
                }
            }
            OFFICIAL_YT -> if (useAccessibilityDetection) {
                val fromKatnissHint = lastWindowPackage == ASSISTANT_PKG
                onStartDetected(LaunchSource.ACCESSIBILITY, null, event.className?.toString(), fromKatnissHint)
            }
        }
        if (useAccessibilityDetection && pkg != packageName) {
            lastWindowPackage = pkg
        }
    }

    override fun onInterrupt() {
        // No interruptible feedback to cancel.
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        try {
            logcatProcess?.destroy()
        } catch (_: Exception) {
        }
        logcatThread?.interrupt()
        logcatThread = null
        stopTizenWatch()
        endGuard.run()
        overlay.hide(null)
        EventLog.i("Service destroyed")
    }
}
