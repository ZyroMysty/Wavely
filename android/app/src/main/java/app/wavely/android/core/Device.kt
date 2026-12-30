package app.wavely.android.core

import android.app.Activity
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.util.Log
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Was gerade um die App herum los ist: Internet, WLAN, ob sie zu sehen ist */
class Device(app: Application) {
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val _online = MutableStateFlow(false)

    /** Es gibt eine Verbindung (ob sie wirklich ins Internet führt, zeigt erst der Versuch) */
    val online: StateFlow<Boolean> = _online.asStateFlow()

    private val _unmetered = MutableStateFlow(false)

    /** WLAN oder eine andere Verbindung ohne begrenztes Datenvolumen */
    val unmetered: StateFlow<Boolean> = _unmetered.asStateFlow()

    private val _foreground = MutableStateFlow(false)
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    private var visible = WeakReference<Activity>(null)

    /** Sichtbare Seite, z. B. um eine Erlaubnis zu erfragen */
    val activity: Activity? get() = visible.get()

    init {
        connection(connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities))
        try {
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = connection(capabilities)
                override fun onLost(network: Network) = connection(null)
            })
        } catch (e: RuntimeException) {
            // Manche Geräte erlauben nur wenige solcher Anmeldungen: dann lieber alles versuchen
            Log.w("Wavely", "Verbindung beobachten", e)
            _online.value = true
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                visible = WeakReference(activity)
                started++
                _foreground.value = true
            }

            override fun onActivityStopped(activity: Activity) {
                if (visible.get() === activity) visible.clear()
                _foreground.value = --started > 0
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun connection(capabilities: NetworkCapabilities?) {
        _online.value = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        _unmetered.value = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }
}
