package dev.freefall.mobile

import android.app.Application
import android.content.Intent
import dev.freefall.mobile.agent.AgentConfig
import dev.freefall.mobile.agent.AgentController
import dev.freefall.mobile.agent.AgentListener
import dev.freefall.mobile.agent.AgentStatus
import dev.freefall.mobile.agent.StartResult
import dev.freefall.mobile.core.InstantCommands
import dev.freefall.mobile.android.AgentService
import dev.freefall.mobile.android.FreefallAccessibilityService
import dev.freefall.mobile.core.Mode
import dev.freefall.mobile.core.Redact
import dev.freefall.mobile.data.SecureStore
import dev.freefall.mobile.data.Settings
import dev.freefall.mobile.provider.ErrorKind
import dev.freefall.mobile.provider.LlmProvider
import dev.freefall.mobile.provider.OpenAiCompatibleProvider
import dev.freefall.mobile.provider.ProviderConfig
import dev.freefall.mobile.provider.ProviderException
import dev.freefall.mobile.provider.ResilientProvider
import dev.freefall.mobile.provider.RetryPolicy
import java.io.File

class FreefallApp : Application() {
    lateinit var settings: Settings
        private set
    lateinit var secure: SecureStore
        private set
    lateinit var controller: AgentController
        private set
    lateinit var runsDir: File
        private set

    /** Live mode must be armed (confirmed) in the app once per process before any live run can start. */
    @Volatile
    var liveArmed: Boolean = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = Settings(this)
        secure = SecureStore(this)
        runsDir = File(filesDir, "runs")
        Redact.register(secure.getApiKey())
        controller = AgentController(
            deviceProvider = { FreefallAccessibilityService.instance?.device },
            providerFactory = { onRetry -> buildProvider(onRetry) },
            configProvider = { buildConfig() },
            logDir = runsDir,
        )
        controller.addListener(object : AgentListener {
            private var wasActive = false

            override fun onStatus(status: AgentStatus) {
                val active = status.state.active
                val started = active && !wasActive
                wasActive = active
                if (started) {
                    try {
                        startForegroundService(Intent(this@FreefallApp, AgentService::class.java))
                    } catch (_: Exception) {
                        // Background start refused by the OS: the run continues; the overlay still has Stop.
                    }
                }
            }
        })
    }

    /** Single entry point for "run this task" from the app, the floating button and voice. */
    fun submitTask(text: String, source: String): StartResult {
        val mode = settings.mode
        if (mode == Mode.LIVE && !liveArmed) {
            return StartResult.Refused("Live mode is not armed. Open Freefall and confirm Live mode first (or switch to Dry-run).")
        }
        val (w, h) = resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        if (InstantCommands.match(text, w, h) == null) {
            if (settings.baseUrl.isBlank() || secure.getApiKey().isNullOrBlank()) {
                return StartResult.Refused("Add the provider base URL and API key in Settings first.")
            }
            if (settings.modelId.isBlank()) return StartResult.Refused("No model selected. Open Settings and fetch models.")
        }
        return controller.start(text, source)
    }

    fun buildProvider(onRetry: (Int, ProviderException, Long) -> Unit = { _, _, _ -> }): LlmProvider {
        val base = settings.baseUrl.trim()
        val key = secure.getApiKey()
        if (base.isBlank()) throw ProviderException(ErrorKind.CONFIG, "Base URL is empty. Open Settings and enter the provider base URL.")
        if (key.isNullOrBlank()) throw ProviderException(ErrorKind.CONFIG, "No API key saved. Open Settings and enter your key.")
        val inner = OpenAiCompatibleProvider(ProviderConfig(base, key))
        return ResilientProvider(inner, RetryPolicy(maxRetries = settings.maxRetries), onRetry = onRetry)
    }

    fun buildConfig(): AgentConfig {
        val selected = settings.selectedModel()
        val vision = when (settings.screenshotMode) {
            "on" -> true
            "off" -> false
            else -> selected?.vision ?: false
        }
        val mode: Mode = settings.mode
        return AgentConfig(
            model = settings.modelId,
            vision = vision,
            mode = mode,
            confirmations = settings.confirmations,
            maxTurns = settings.maxTurnsLive,
        )
    }

    companion object {
        lateinit var instance: FreefallApp
            private set
    }
}
