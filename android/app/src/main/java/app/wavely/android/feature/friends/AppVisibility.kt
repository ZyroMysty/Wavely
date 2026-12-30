package app.wavely.android.feature.friends

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Ist die App gerade zu sehen? */
internal class AppVisibility(app: Application) : Application.ActivityLifecycleCallbacks {
    private var started = 0
    val visible get() = started > 0
    var onShow: () -> Unit = {}

    init {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) onShow()
    }

    override fun onActivityStopped(activity: Activity) {
        started--
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
