package io.github.xiaotong6666.maihoku.features.aipro

import android.app.Activity
import io.github.xiaotong6666.maihoku.hook.BaseHook
import io.github.xiaotong6666.maihoku.hook.HookRuntime
import io.github.xiaotong6666.maihoku.MaiHokuLog as Log

/** Owns the AI Pro billing session lifecycle inside Google One activities. */
object AiProHook : BaseHook() {
    override val name = "AiProHook"

    private const val TAG = "AiPro"

    override fun init(runtime: HookRuntime) {
        runtime.hooks.method(
            Activity::class.java.getDeclaredMethod("onDestroy"),
            "aipro.activity.destroy",
        ) {
            before {
                val activity = thisObject as? Activity ?: return@before
                AiProSessionRegistry.close(activity)
            }
        }
        Log.i(TAG, "AI Pro session lifecycle hook installed")
    }
}
