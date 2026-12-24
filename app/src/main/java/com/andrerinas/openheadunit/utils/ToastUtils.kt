package com.andrerinas.openheadunit.utils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

object ToastUtils {
    private const val EXTENDED_REPEAT_INTERVAL_MS = 3_200L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeExtendedToast: Toast? = null
    private var pendingExtendedRunnable: Runnable? = null

    @JvmStatic
    fun showToast(context: Context, text: String, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(context, text, duration).show()
    }

    @JvmStatic
    fun showToast(context: Context, resId: Int, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(context, resId, duration).show()
    }

    /**
     * Shows a long toast repeatedly so short notices that ask the driver to act on the phone stay
     * readable (~7 s for the default 2 repeats). Cancels any previous extended toast.
     */
    @JvmStatic
    fun showExtendedToast(context: Context, text: String, repeats: Int = 2) {
        val appContext = context.applicationContext
        val count = repeats.coerceAtLeast(1)
        mainHandler.post {
            pendingExtendedRunnable?.let(mainHandler::removeCallbacks)
            pendingExtendedRunnable = null
            activeExtendedToast?.cancel()
            activeExtendedToast = null

            var remaining = count
            val showNext = object : Runnable {
                override fun run() {
                    if (remaining <= 0) {
                        pendingExtendedRunnable = null
                        return
                    }
                    remaining--
                    activeExtendedToast?.cancel()
                    activeExtendedToast = Toast.makeText(appContext, text, Toast.LENGTH_LONG).also { it.show() }
                    if (remaining > 0) {
                        pendingExtendedRunnable = this
                        mainHandler.postDelayed(this, EXTENDED_REPEAT_INTERVAL_MS)
                    } else {
                        pendingExtendedRunnable = null
                    }
                }
            }
            showNext.run()
        }
    }
}
