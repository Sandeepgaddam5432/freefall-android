package dev.freefall.mobile.android

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import dev.freefall.mobile.FreefallApp
import dev.freefall.mobile.core.KillSwitch

/**
 * The agent's hands and eyes. Declared in `accessibility_service_config.xml` with exactly the capabilities
 * used: read window content, perform gestures, take screenshots, filter key events (volume-down x2 = stop).
 * It does nothing until the user starts a task.
 */
class FreefallAccessibilityService : AccessibilityService() {
    var device: AndroidDevice? = null
        private set
    private var overlay: Overlay? = null
    private val killSwitch = KillSwitch(1.0)

    override fun onServiceConnected() {
        super.onServiceConnected()
        val ov = Overlay(this)
        overlay = ov
        device = AndroidDevice(this, ov)
        instance = this
        ov.attach()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (event.packageName?.toString() == packageName) return // our own overlay / app UI
        val dev = device ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> dev.markChange()
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                dev.markChange()
                // Not ours (no gesture/action of ours is in flight): the user is touching the phone. Pause.
                if (!dev.isBusy()) FreefallApp.instance.controller.onUserInput()
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val controller = FreefallApp.instance.controller
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && controller.isRunning) {
            if (event.action == KeyEvent.ACTION_DOWN && killSwitch.onKeyDown(SystemClock.elapsedRealtime() / 1000.0)) {
                controller.stop("Stopped: volume-down pressed twice")
                killSwitch.reset()
            }
            return true // swallow while an agent run is active so the double press cannot change the volume
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        FreefallApp.instance.controller.stop("Accessibility service was interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        FreefallApp.instance.controller.stop("Accessibility service was turned off")
        overlay?.detach()
        overlay = null
        device = null
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    fun overlayController(): Overlay? = overlay

    companion object {
        @Volatile
        var instance: FreefallAccessibilityService? = null
    }
}
