package io.pickwick.plus.ui

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.pickwick.plus.data.AppLockSettings
import io.pickwick.plus.data.PrefsStore

/**
 * Process-wide lock flag. A singleton, not per-activity state: after a relock
 * the launcher resumes whatever activity was on top (often the player, whose
 * onCreate never re-runs), so every activity must be able to consult the same
 * answer without owning it.
 */
object AppLock {

    val locked = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Called once from Application.onCreate. */
    fun init(app: Application) {
        // scoped = false: the parental lock guards the device's TV, not a
        // profile — it must hold no matter who is signed in.
        val settings = AppLockSettings(PrefsStore(app, "applock", scoped = false))
        // The lock is a parental control for the TV form factor only; phones
        // are the parent's own device and never gate.
        fun shouldLock() = isTelevision(app) && settings.isConfigured
        // A fresh process starts locked: process death while backgrounded must
        // not become a free unlock.
        locked.value = shouldLock()
        // Relock on process background covers Home, launcher switch, and TV
        // sleep in one hook; unlocking is two seconds, so err toward locking.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    if (shouldLock()) locked.value = true
                }
            }
        )
    }

    fun unlock() {
        locked.value = false
    }
}
