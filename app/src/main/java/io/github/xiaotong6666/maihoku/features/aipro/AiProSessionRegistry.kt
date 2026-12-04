package io.github.xiaotong6666.maihoku.features.aipro

import android.app.Activity
import java.util.WeakHashMap

/** Activity-scoped sessions so the Freebies submenu survives configuration changes. */
internal object AiProSessionRegistry {
    private val sessions = WeakHashMap<Activity, AiProBillingSession>()

    @Synchronized
    fun getOrCreate(activity: Activity): AiProBillingSession = sessions.getOrPut(activity) {
        AiProBillingSession(activity)
    }

    @Synchronized
    fun close(activity: Activity) {
        sessions.remove(activity)?.close()
    }
}
