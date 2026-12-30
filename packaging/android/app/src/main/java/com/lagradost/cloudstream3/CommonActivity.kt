package com.lagradost.cloudstream3

import android.app.Activity
import android.widget.Toast
import java.lang.ref.WeakReference

/**
 * Minimal host compatibility stub for extensions calling CommonActivity helpers.
 */
object CommonActivity {
    private var activityRef: WeakReference<Activity>? = null

    @JvmStatic
    var activity: Activity?
        get() = activityRef?.get()
        set(value) {
            activityRef = value?.let { WeakReference(it) }
        }

    @JvmStatic
    fun showToast(message: String?, duration: Int = Toast.LENGTH_SHORT) {
        CloudStreamApp.showToast(message, duration)
    }

    @JvmStatic
    fun showToast(activity: Activity?, message: String?, duration: Int = Toast.LENGTH_SHORT) {
        CloudStreamApp.showToast(message, duration)
    }
}
