package dev.freefall.mobile.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import dev.freefall.mobile.agent.Device
import dev.freefall.mobile.agent.ExecResult
import dev.freefall.mobile.agent.Observation
import dev.freefall.mobile.agent.UiElement
import dev.freefall.mobile.core.Command
import dev.freefall.mobile.core.SystemKey
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The phone, as the agent sees it: screenshots via AccessibilityService.takeScreenshot (no MediaProjection,
 * so no recurring "start recording" consent), UI element table from the accessibility tree, and actions via
 * dispatchGesture / performAction / global actions / launch intents.
 */
class AndroidDevice(private val service: AccessibilityService, private val overlay: Overlay) : Device {
    private val executor = Executors.newSingleThreadExecutor()
    private var nodes: Map<Int, AccessibilityNodeInfo> = emptyMap()

    @Volatile
    var lastChangeNs: Long = System.nanoTime()
        private set

    @Volatile
    private var busyUntilNs: Long = 0L

    fun markChange() {
        lastChangeNs = System.nanoTime()
    }

    /** True while our own gestures/actions run (and shortly after): UI events then are not the user's. */
    fun isBusy(): Boolean = System.nanoTime() < busyUntilNs

    override fun screenSize(): Pair<Int, Int> {
        val m = service.resources.displayMetrics
        return m.widthPixels to m.heightPixels
    }

    // ------------------------------------------------------------------------------------- observe

    override fun observe(wantScreenshot: Boolean): Observation? {
        val (sw, sh) = screenSize()
        var bitmap: Bitmap? = null
        var note: String? = null
        val capturedNs: Long
        if (wantScreenshot) {
            overlay.hideForCapture()
            try {
                bitmap = captureScreenshot()
            } finally {
                overlay.showAfterCapture()
            }
            capturedNs = System.nanoTime()
            if (bitmap == null) note = "Screenshot failed or the screen is protected; use the element table."
        } else {
            capturedNs = System.nanoTime()
        }
        var root: AccessibilityNodeInfo? = service.rootInActiveWindow
        var tries = 0
        while (root == null && tries++ < 4) {
            Thread.sleep(150)
            root = service.rootInActiveWindow
        }
        val map = LinkedHashMap<Int, AccessibilityNodeInfo>()
        val elements = if (root != null) collect(root, map, sw, sh) else emptyList()
        nodes = map
        if (root == null) note = (note ?: "") + " No accessibility tree for the active window."

        var jpeg: ByteArray? = null
        var shotW = sw
        var shotH = sh
        var scale = 1f
        if (bitmap != null) {
            val longEdge = maxOf(bitmap.width, bitmap.height)
            scale = if (longEdge > MAX_EDGE) MAX_EDGE.toFloat() / longEdge else 1f
            val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true) else bitmap
            shotW = scaled.width
            shotH = scaled.height
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 68, out)
            jpeg = out.toByteArray()
            if (scaled !== bitmap) scaled.recycle()
            scale = shotW.toFloat() / bitmap.width
            bitmap.recycle()
        }
        return Observation(sw, sh, shotW, shotH, scale, jpeg, elements, root?.packageName?.toString(), capturedNs, note?.trim())
    }

    private fun captureScreenshot(): Bitmap? {
        repeat(3) {
            val latch = CountDownLatch(1)
            val result = AtomicReference<Bitmap?>(null)
            val error = AtomicReference(0)
            service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                        result.set(hw?.copy(Bitmap.Config.ARGB_8888, false))
                        hw?.recycle()
                    } catch (_: Exception) {
                    } finally {
                        try {
                            screenshot.hardwareBuffer.close()
                        } catch (_: Exception) {
                        }
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    error.set(errorCode)
                    latch.countDown()
                }
            })
            latch.await(4, TimeUnit.SECONDS)
            result.get()?.let { return it }
            if (error.get() == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) Thread.sleep(1100) else return null
        }
        return null
    }

    private fun collect(root: AccessibilityNodeInfo, map: MutableMap<Int, AccessibilityNodeInfo>, sw: Int, sh: Int): List<UiElement> {
        val out = ArrayList<UiElement>()
        var nextId = 1
        val rect = Rect()
        fun labelOf(n: AccessibilityNodeInfo): String {
            val own = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            if (own.isNotEmpty() || !n.isClickable) return own
            val parts = ArrayList<String>()
            fun gather(c: AccessibilityNodeInfo?, depth: Int) {
                if (c == null || depth > 3 || parts.size >= 3) return
                val t = (c.text ?: c.contentDescription)?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) parts += t
                for (i in 0 until c.childCount) gather(c.getChild(i), depth + 1)
            }
            for (i in 0 until n.childCount) gather(n.getChild(i), 1)
            return parts.joinToString(" ")
        }

        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || out.size >= MAX_ELEMENTS) return
            if (n.isVisibleToUser) {
                n.getBoundsInScreen(rect)
                val interactive = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable || n.isLongClickable
                val label = labelOf(n)
                val hint = n.hintText?.toString().orEmpty().ifBlank {
                    n.viewIdResourceName?.substringAfterLast('/').orEmpty()
                }
                val onScreen = rect.width() > 0 && rect.height() > 0 && rect.right > 0 && rect.bottom > 0 && rect.left < sw && rect.top < sh
                if (onScreen && (interactive || label.isNotEmpty())) {
                    val cls = n.className?.toString().orEmpty().substringAfterLast('.')
                    val role = when {
                        n.isEditable || cls.contains("EditText") -> "input"
                        cls.contains("Button") -> "button"
                        cls.contains("Switch") || cls.contains("CheckBox") || cls.contains("Toggle") || cls.contains("Radio") -> "toggle"
                        cls.contains("Image") -> "image"
                        cls.contains("TextView") -> "text"
                        n.isClickable -> "button"
                        else -> "view"
                    }
                    val id = nextId++
                    map[id] = n
                    out += UiElement(
                        id = id, role = role, label = label.take(120), hint = hint.take(60),
                        left = rect.left.coerceAtLeast(0), top = rect.top.coerceAtLeast(0),
                        right = rect.right.coerceAtMost(sw), bottom = rect.bottom.coerceAtMost(sh),
                        clickable = n.isClickable, editable = n.isEditable, password = n.isPassword,
                        focused = n.isFocused || n.isAccessibilityFocused,
                        checked = if (n.isCheckable) n.isChecked else null,
                        scrollable = n.isScrollable, packageName = n.packageName?.toString(),
                    )
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out
    }

    // -------------------------------------------------------------------------------------- execute

    override fun execute(cmd: Command, obs: Observation): ExecResult {
        busyUntilNs = Long.MAX_VALUE
        try {
            return run(cmd, obs)
        } catch (e: Exception) {
            return ExecResult(false, "error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            markChange()
            busyUntilNs = System.nanoTime() + 700_000_000L
        }
    }

    private fun run(cmd: Command, obs: Observation): ExecResult = when (cmd) {
        is Command.Tap -> tap(obs.toScreenX(cmd.x), obs.toScreenY(cmd.y), cmd.count, cmd.long)
        is Command.Swipe -> swipe(obs.toScreenX(cmd.x1), obs.toScreenY(cmd.y1), obs.toScreenX(cmd.x2), obs.toScreenY(cmd.y2), cmd.durationMs)
        is Command.Scroll -> scroll(obs, cmd)
        is Command.ElPress -> pressElement(cmd.id, obs)
        is Command.ElType -> typeInto(nodes[cmd.id], cmd.text, replace = true)
        is Command.TypeText -> typeFocused(cmd.text, obs)
        is Command.Press -> pressKey(cmd.key)
        is Command.Open -> open(cmd.target)
        else -> ExecResult(true, "nothing to execute")
    }

    private fun gesture(vararg strokes: GestureDescription.StrokeDescription): ExecResult {
        val b = GestureDescription.Builder()
        strokes.forEach { b.addStroke(it) }
        val latch = CountDownLatch(1)
        val ok = AtomicReference(false)
        val accepted = service.dispatchGesture(b.build(), object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                ok.set(true)
                latch.countDown()
            }

            override fun onCancelled(g: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        if (!accepted) return ExecResult(false, "the system rejected the gesture")
        latch.await(5, TimeUnit.SECONDS)
        return if (ok.get()) ExecResult(true, "ok") else ExecResult(false, "gesture was cancelled (maybe a secure screen or you touched the phone)")
    }

    private fun tap(x: Int, y: Int, count: Int, long: Boolean): ExecResult {
        val p = { Path().apply { moveTo(x.toFloat(), y.toFloat()) } }
        val dur = if (long) 800L else 50L
        return if (count >= 2) {
            gesture(
                GestureDescription.StrokeDescription(p(), 0, 50),
                GestureDescription.StrokeDescription(p(), 130, 50),
            )
        } else gesture(GestureDescription.StrokeDescription(p(), 0, dur))
    }

    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): ExecResult {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return gesture(GestureDescription.StrokeDescription(path, 0, ms.toLong()))
    }

    private fun scroll(obs: Observation, c: Command.Scroll): ExecResult {
        val x = obs.toScreenX(c.x)
        val y = obs.toScreenY(c.y)
        val dx = (c.dx / obs.scale).toInt()
        val dy = (c.dy / obs.scale).toInt()
        val minY = (obs.screenHeight * 0.06f).toInt()
        val maxY = (obs.screenHeight * 0.92f).toInt()
        // Content scrolls DOWN when the finger moves UP.
        val y1 = (y + dy / 2).coerceIn(minY, maxY)
        val y2 = (y - dy / 2).coerceIn(minY, maxY)
        val x1 = (x + dx / 2).coerceIn(8, obs.screenWidth - 8)
        val x2 = (x - dx / 2).coerceIn(8, obs.screenWidth - 8)
        return swipe(x1, y1, x2, y2, 400)
    }

    private fun pressElement(id: Int, obs: Observation): ExecResult {
        val node = nodes[id]
        val el = obs.element(id)
        if (node != null && node.refresh()) {
            var cur: AccessibilityNodeInfo? = node
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return ExecResult(true, "clicked element #$id")
                cur = cur.parent
                depth++
            }
        }
        if (el != null) {
            val r = tap(el.centerX, el.centerY, 1, false)
            return if (r.ok) ExecResult(true, "tapped center of element #$id") else r
        }
        return ExecResult(false, "element #$id is no longer on screen")
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun typeInto(node: AccessibilityNodeInfo?, text: String, replace: Boolean): ExecResult {
        if (node == null || !node.refresh()) return ExecResult(false, "the text field is no longer on screen")
        if (!node.isEditable) return ExecResult(false, "that element is not a text field")
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val current = if (replace || node.isShowingHintText) "" else node.text?.toString().orEmpty()
        return if (setText(node, current + text)) ExecResult(true, "typed ${text.length} characters") else ExecResult(false, "the field rejected the text")
    }

    private fun focusedInput(obs: Observation): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) return it }
        // No focused field: if exactly one field is on screen, use it.
        val editable = obs.elements.filter { it.editable }
        if (editable.size == 1) {
            val n = nodes[editable[0].id]
            if (n != null && n.refresh()) {
                n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                return n
            }
        }
        return null
    }

    private fun typeFocused(text: String, obs: Observation): ExecResult {
        val node = focusedInput(obs) ?: return ExecResult(false, "no text field is focused: click a field first, or use type #N")
        return typeInto(node, text, replace = false)
    }

    private fun pressKey(key: SystemKey): ExecResult {
        val ok = when (key) {
            SystemKey.BACK -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            SystemKey.HOME -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            SystemKey.RECENTS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            SystemKey.NOTIFICATIONS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            SystemKey.QUICK_SETTINGS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            SystemKey.LOCK -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            SystemKey.ENTER -> {
                val node = service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                node?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false
            }
        }
        return if (ok) ExecResult(true, "pressed ${key.word}") else ExecResult(false, "could not press ${key.word}" + if (key == SystemKey.ENTER) " (no focused text field)" else "")
    }

    private fun open(target: String): ExecResult {
        val t = target.trim()
        val scheme = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):").find(t)?.groupValues?.get(1)?.lowercase()
        try {
            if (scheme != null) {
                val uri = Uri.parse(t)
                val intent = when (scheme) {
                    "mailto", "sms", "smsto" -> Intent(Intent.ACTION_SENDTO, uri)
                    "tel" -> Intent(Intent.ACTION_DIAL, uri)
                    else -> Intent(Intent.ACTION_VIEW, uri)
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                service.startActivity(intent)
                return ExecResult(true, "opened $scheme link")
            }
            val pm = service.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(launcher, 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            val q = norm(t)
            val match = apps.firstOrNull { norm(it.first) == q }
                ?: apps.firstOrNull { norm(it.first).startsWith(q) }
                ?: apps.firstOrNull { norm(it.first).contains(q) }
                ?: apps.firstOrNull { it.second.equals(t, true) }
                ?: return ExecResult(false, "no installed app is named \"$t\"")
            val intent = pm.getLaunchIntentForPackage(match.second) ?: return ExecResult(false, "${match.first} cannot be launched")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            service.startActivity(intent)
            return ExecResult(true, "opened ${match.first}")
        } catch (e: ActivityNotFoundException) {
            return ExecResult(false, "nothing on this phone can open \"$t\"")
        }
    }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ---------------------------------------------------------------------------------- feedback UI

    override fun showTarget(cmd: Command, obs: Observation, label: String, dryRun: Boolean) {
        overlay.showMarker(cmd, obs, label, dryRun)
    }

    override fun confirm(reason: String, description: String, timeoutMs: Long): Boolean =
        overlay.confirm(reason, description, timeoutMs)

    override fun cancelConfirm() = overlay.cancelConfirm()

    override fun awaitUiChange(sinceNs: Long, timeoutMs: Long): Long? {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            val c = lastChangeNs
            if (c > sinceNs) return c
            Thread.sleep(20)
        }
        return null
    }

    override fun awaitSettle(quietMs: Long, maxMs: Long) {
        val end = System.nanoTime() + maxMs * 1_000_000
        while (System.nanoTime() < end) {
            if (System.nanoTime() - lastChangeNs >= quietMs * 1_000_000) return
            Thread.sleep(40)
        }
    }

    override fun say(text: String) {
        // Replies are shown in the app feed and notification; nothing extra to do on the device.
    }

    private companion object {
        const val MAX_EDGE = 1024
        const val MAX_ELEMENTS = 90
    }
}
