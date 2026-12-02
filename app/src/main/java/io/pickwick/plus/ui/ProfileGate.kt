package io.pickwick.plus.ui

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.pickwick.plus.data.ProfileStore

/**
 * Process-wide "must pass the profile gate" flag, mirroring [AppLock]'s shape.
 * Pick a profile (when more than one exists), then the profile's PIN if it has
 * one. On TV this is the app's FIRST screen and its real lock: a set-top box is
 * a shared screen, so "who's watching" is asked every time the app comes back,
 * and a profile PIN entered there also clears the parental lock (MainActivity)
 * — one door, one key. Phones keep the streaming-app idiom: armed on a fresh
 * process only, because switching apps on your own device shouldn't re-ask.
 */
object ProfileGate {

    val pending = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** Guards the observer against [init]'s second caller — the Send-to-TV
     *  import re-arms through the same entry point. */
    private var watching = false

    /** Called from Application.onCreate, and again after an import replaces
     *  the profile registry. */
    fun init(app: Application) {
        val store = ProfileStore(app)
        // One PIN-less profile is the pre-profiles world: no gate, no new
        // screens, an existing install boots exactly as before. Read fresh on
        // every call — profiles come and go while the process lives.
        fun armed() = store.profiles().size > 1 || store.hasPin(store.activeId)
        pending.value = armed()
        if (watching || !isTelevision(app)) return
        watching = true
        // Home, launcher switch and TV sleep in one hook, exactly like the
        // parental lock's relock — the two gates must not disagree about what
        // "the app came back" means.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    if (armed()) pending.value = true
                }
            }
        )
    }

    fun clear() {
        pending.value = false
    }
}
