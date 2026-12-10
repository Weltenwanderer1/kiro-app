package app.kiro

import android.app.Application
import app.kiro.i18n.Lang
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

open class KiroApplication : Application() {
    lateinit var container: AppContainer
        private set

    /** The process name; tests override it (a Robolectric run has no `:crash` process of its own). */
    internal open fun currentProcessName(): String? = getProcessName()

    /** The container of this process; tests replace the Keystore box. */
    internal open fun newContainer(): AppContainer = AppContainer(this)

    override fun onCreate() {
        super.onCreate()
        // First thing, also in the `:crash` process: every localized text (even the crash screen's) goes through the language layer.
        Lang.init(this)
        // The crash-report screen (0.9.2) runs in its own process and must stay free of everything that could fail at start:
        // no crash handler of its own (a crash there must not reopen itself), no container, no lifecycle observer.
        if (isCrashProcess(currentProcessName())) return
        CrashLog.install(this)
        container = newContainer()
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = container.onForeground()
            override fun onStop(owner: LifecycleOwner) = container.onBackground()
        })
    }

    companion object {
        const val CRASH_PROCESS_SUFFIX = ":crash"
        fun isCrashProcess(name: String?) = name != null && name.endsWith(CRASH_PROCESS_SUFFIX)
    }
}
