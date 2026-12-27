package io.github.rnjnkr.tizentubebridge

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.util.TypedValue
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * TV-friendly status screen reachable from Settings > Accessibility > YouTube TV Interceptor
 * (no launcher icon, so the TV app drawer stays clean). Shows permission/service health,
 * loaded pins, and recent [EventLog] entries.
 */
class StatusActivity : Activity() {

    private lateinit var body: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EventLog.init(this)

        val pad = dp(24f)
        val header = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
        }

        val refresh = actionButton("Refresh") { render() }
        val testRedirect = actionButton("Test Redirect") { launchTestRedirect() }
        val clearLog = actionButton("Clear Log") {
            EventLog.clear()
            render()
            Toast.makeText(this@StatusActivity, "Event log cleared", Toast.LENGTH_SHORT).show()
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            addView(refresh)
            addView(testRedirect, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(16f) })
            addView(clearLog, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(16f) })
        }

        body = TextView(this).apply {
            setTextColor(0xFFD8DEE9.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(header)
            addView(actions, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12f)
                bottomMargin = dp(16f)
            })
            addView(body)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF12161F.toInt())
            addView(content)
        }

        setContentView(scroll)
        refresh.requestFocus()
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val sb = StringBuilder()

        sb.appendLine("=== Service & Permissions ===")
        sb.appendLine("Accessibility enabled : ${yesNo(isAccessibilityEnabled())}")
        sb.appendLine("Media listener access : ${yesNo(hasMediaListenerAccess())}")
        sb.appendLine("READ_LOGS             : ${yesNo(hasPermission(Manifest.permission.READ_LOGS))}")
        sb.appendLine("DUMP                  : ${yesNo(hasPermission(Manifest.permission.DUMP))}")
        sb.appendLine("PACKAGE_USAGE_STATS   : ${yesNo(hasUsageStats())}")
        sb.appendLine()

        val stats = EventLog.stats()
        sb.appendLine("=== Last 24h Summary ===")
        sb.appendLine("Redirects             : ${stats.redirects}")
        sb.appendLine("Pin hits              : ${stats.pinHits}")
        sb.appendLine("Black-screen recovers : ${stats.recoveries}")
        sb.appendLine()

        val store = PinStore(this)
        val pins = store.allPins()
        sb.appendLine("=== Loaded Pins (${pins.size}) ===")
        store.filePath()?.let { sb.appendLine("File: $it") }
        if (pins.isEmpty()) {
            sb.appendLine("(none)")
        } else {
            for ((phrase, url) in pins) {
                sb.appendLine("• $phrase -> $url")
            }
        }
        sb.appendLine()

        val logs = EventLog.readRecent(40)
        sb.appendLine("=== Recent Events (${logs.size}) ===")
        if (logs.isEmpty()) {
            sb.appendLine("(no events yet)")
        } else {
            for (line in logs.asReversed()) {
                sb.appendLine(line.substringAfter('\t'))
            }
        }

        body.text = sb.toString()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val comp = ComponentName(this, YouTubeInterceptorService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(comp, ignoreCase = true) }
    }

    private fun hasMediaListenerAccess(): Boolean = try {
        val mgr = getSystemService(MediaSessionManager::class.java)
        mgr.getActiveSessions(ComponentName(this, MediaListenerService::class.java))
        true
    } catch (_: SecurityException) {
        false
    }

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hasUsageStats(): Boolean {
        if (hasPermission(Manifest.permission.PACKAGE_USAGE_STATS)) return true
        val appOps = getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button {
        val radius = dp(8f).toFloat()
        fun pill(fill: Int, strokeColor: Int, strokeWidthDp: Float) = GradientDrawable().apply {
            cornerRadius = radius
            setColor(fill)
            setStroke(dp(strokeWidthDp), strokeColor)
        }
        val bg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill(0xFF7BE8FF.toInt(), Color.WHITE, 3f))
            addState(intArrayOf(android.R.attr.state_focused), pill(0xFF3DD9FF.toInt(), Color.WHITE, 3f))
            addState(intArrayOf(), pill(0xFF1E293B.toInt(), 0xFF475569.toInt(), 1f))
        }
        val textColors = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_focused),
                intArrayOf()
            ),
            intArrayOf(0xFF0B1120.toInt(), 0xFF0B1120.toInt(), 0xFFE2E8F0.toInt())
        )
        return Button(this).apply {
            text = label
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = true
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(textColors)
            background = bg
            stateListAnimator = null
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
            setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.06f else 1.0f
                v.scaleX = scale
                v.scaleY = scale
            }
            setOnClickListener { onClick() }
        }
    }

    private fun launchTestRedirect() {
        val url = PinStore(this).allPins().values.firstOrNull()
        val comp = ComponentName("io.gh.reisxd.tizentube.cobalt", "dev.cobalt.app.MainActivity")
        val intent = if (url != null) {
            EventLog.i("Manual test redirect: $url")
            Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse(url)
                component = comp
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        } else {
            EventLog.i("Manual test launch: TizenTube home")
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                component = comp
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            EventLog.e("Test redirect failed", e)
            Toast.makeText(this, "Failed to launch TizenTube: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun yesNo(ok: Boolean): String = if (ok) "OK" else "MISSING"

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
}
