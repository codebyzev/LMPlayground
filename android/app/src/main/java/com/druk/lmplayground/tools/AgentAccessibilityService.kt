package com.druk.lmplayground.tools

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "AI UI access": the bridge that lets the loaded model see and operate the
 * screen like the user does — read what's on screen, tap, type, scroll,
 * swipe and press Back / Home / Recents.
 *
 * Android only allows this through an Accessibility Service the user turns on
 * themselves (Settings → Accessibility → LM Playground AI UI access).
 * [UiAccessTool] talks to the running instance through [instance].
 */
class AgentAccessibilityService : AccessibilityService() {

    /** Element ids from the last [describeScreen], so the model can say "tap 12". */
    private val elements = mutableMapOf<Int, Element>()

    private data class Element(val node: AccessibilityNodeInfo, val bounds: Rect)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Nothing to do: the model reads the screen on demand.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    // --- reading the screen ----------------------------------------------

    @Synchronized
    fun describeScreen(): String {
        elements.clear()
        val sb = StringBuilder()
        val size = screenSize()
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: "unknown"
        sb.append("App: ").append(appLabel(pkg)).append(" (").append(pkg).append(")")
        sb.append("  Screen: ").append(size.x).append("x").append(size.y).append('\n')

        val keyboardOpen = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (keyboardOpen) sb.append("Keyboard is open.\n")

        if (root == null) {
            sb.append("(Screen content not available — the screen may be locked or changing.)")
            return sb.toString()
        }
        var nextId = 1
        var truncated = false
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_DEPTH) return
            if (!node.isVisibleToUser) return
            if (nextId > MAX_ELEMENTS || sb.length > MAX_CHARS) { truncated = true; return }

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = node.hintText?.toString()?.trim().orEmpty()
            val interesting = node.isClickable || node.isLongClickable || node.isEditable ||
                node.isScrollable || node.isCheckable || text.isNotEmpty() || desc.isNotEmpty()

            if (interesting) {
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (!bounds.isEmpty) {
                    val id = nextId++
                    elements[id] = Element(node, bounds)
                    sb.append('[').append(id).append("] ")
                    sb.append(shortClass(node.className?.toString()))
                    val label = when {
                        text.isNotEmpty() -> text
                        desc.isNotEmpty() -> desc
                        else -> ""
                    }
                    if (label.isNotEmpty()) sb.append(" \"").append(clip(label)).append('"')
                    if (desc.isNotEmpty() && text.isNotEmpty() && desc != text) {
                        sb.append(" (").append(clip(desc)).append(')')
                    }
                    if (node.isEditable && text.isEmpty() && hint.isNotEmpty()) {
                        sb.append(" hint=\"").append(clip(hint)).append('"')
                    }
                    val flags = buildList {
                        if (node.isClickable) add("tap")
                        if (node.isLongClickable) add("long-press")
                        if (node.isEditable) add("input")
                        if (node.isScrollable) add("scroll")
                        if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                        if (node.isFocused) add("focused")
                        if (!node.isEnabled) add("disabled")
                        if (node.isSelected) add("selected")
                    }
                    if (flags.isNotEmpty()) sb.append(" [").append(flags.joinToString(",")).append(']')
                    sb.append(" @").append(bounds.centerX()).append(',').append(bounds.centerY()).append('\n')
                }
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        if (nextId == 1) sb.append("(No readable elements on screen.)\n")
        if (truncated) sb.append("(List truncated — scroll or act to see more.)\n")
        return sb.toString().trimEnd()
    }

    // --- acting ----------------------------------------------------------

    @Synchronized
    fun tapElement(id: Int, longPress: Boolean): String {
        val el = elements[id] ?: return "No element [$id] — read the screen again."
        el.node.refresh()
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var target: AccessibilityNodeInfo? = el.node
        var hops = 0
        while (target != null && hops < 6) {
            val supported = if (longPress) target.isLongClickable else target.isClickable
            if (supported && target.performAction(action)) return "ok"
            target = target.parent
            hops++
        }
        return if (gestureTap(el.bounds.centerX().toFloat(), el.bounds.centerY().toFloat(), longPress)) "ok"
        else "Tap on [$id] failed."
    }

    fun gestureTap(x: Float, y: Float, longPress: Boolean): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val duration = if (longPress) 800L else 60L
        return dispatch(GestureDescription.StrokeDescription(path, 0, duration))
    }

    fun gestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 350): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return dispatch(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    private fun dispatch(stroke: GestureDescription.StrokeDescription): Boolean {
        val latch = CountDownLatch(1)
        var completed = false
        val started = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed = true; latch.countDown()
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    latch.countDown()
                }
            },
            null,
        )
        if (!started) return false
        latch.await(3, TimeUnit.SECONDS)
        return completed
    }

    @Synchronized
    fun typeText(id: Int?, text: String, append: Boolean, submit: Boolean): String {
        val node: AccessibilityNodeInfo = if (id != null) {
            val el = elements[id] ?: return "No element [$id] — read the screen again."
            el.node.refresh()
            if (!el.node.isFocused) {
                el.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                el.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                Thread.sleep(250)
            }
            findEditable(el.node) ?: el.node
        } else {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: return "No text field is focused. Tap a text field first or pass its element id."
        }
        val newText = if (append) (node.text?.toString().orEmpty() + text) else text
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
            return "Could not type into that element (it may not be a text field)."
        }
        if (submit) {
            Thread.sleep(150)
            node.refresh()
            val sent = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (!sent) return "Typed the text, but pressing Enter failed — tap the send/search button instead."
        }
        return "ok"
    }

    private fun findEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 5) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) findEditable(node.getChild(i), depth + 1)?.let { return it }
        return null
    }

    @Synchronized
    fun scroll(id: Int?, direction: String): String {
        if (id != null) {
            val el = elements[id] ?: return "No element [$id] — read the screen again."
            el.node.refresh()
            var target: AccessibilityNodeInfo? = el.node
            var hops = 0
            while (target != null && !target.isScrollable && hops < 6) { target = target.parent; hops++ }
            if (target != null) {
                val action = when (direction) {
                    "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                    "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                    "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                    else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                }
                if (target.performAction(action)) return "ok"
                val fallback = if (direction == "up" || direction == "left") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                if (target.performAction(fallback)) return "ok"
            }
        }
        // Fall back to a swipe across the middle of the screen. "down" means
        // reveal content further down, so the finger moves up.
        val s = screenSize()
        val cx = s.x / 2f; val cy = s.y / 2f
        val dy = s.y * 0.3f; val dx = s.x * 0.35f
        val ok = when (direction) {
            "up" -> gestureSwipe(cx, cy - dy, cx, cy + dy)
            "down" -> gestureSwipe(cx, cy + dy, cx, cy - dy)
            "left" -> gestureSwipe(cx - dx, cy, cx + dx, cy)
            else -> gestureSwipe(cx + dx, cy, cx - dx, cy)
        }
        return if (ok) "ok" else "Scroll failed."
    }

    fun global(action: Int): Boolean = performGlobalAction(action)

    // --- apps ------------------------------------------------------------

    fun launcherApps(): List<Pair<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(intent, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    fun openApp(query: String): String {
        val q = query.trim().lowercase()
        val apps = launcherApps()
        val match = apps.firstOrNull { it.second.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: return "No installed app matches \"$query\". Use action=list_apps to see app names."
        val launch = packageManager.getLaunchIntentForPackage(match.second)
            ?: return "${match.first} can't be launched."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(launch)
        return "ok: opened ${match.first}"
    }

    fun openChat(): String {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return "Could not reopen the chat."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        startActivity(launch)
        return "ok"
    }

    // --- helpers ---------------------------------------------------------

    private fun screenSize(): android.graphics.Point {
        val wm = getSystemService(WindowManager::class.java)
        val b = wm.maximumWindowMetrics.bounds
        return android.graphics.Point(b.width(), b.height())
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    private fun shortClass(cls: String?): String {
        val s = cls?.substringAfterLast('.') ?: return "View"
        return when {
            s.contains("EditText") -> "TextField"
            s.contains("Button") -> "Button"
            s.contains("CheckBox") -> "Checkbox"
            s.contains("Switch") -> "Switch"
            s.contains("Image") -> "Image"
            s.contains("TextView") -> "Text"
            s.contains("RecyclerView") || s.contains("ListView") || s.contains("ScrollView") -> "List"
            else -> s
        }
    }

    private fun clip(s: String): String {
        val one = s.replace('\n', ' ').replace("\"", "'")
        return if (one.length > MAX_LABEL) one.take(MAX_LABEL) + "…" else one
    }

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        private const val MAX_ELEMENTS = 150
        private const val MAX_CHARS = 9_000
        private const val MAX_DEPTH = 40
        private const val MAX_LABEL = 80

        /** True when the user has switched the service on in Android's Accessibility settings. */
        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, AgentAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
