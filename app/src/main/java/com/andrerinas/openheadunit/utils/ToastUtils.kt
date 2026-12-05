package com.andrerinas.openheadunit.utils

import android.content.Context
import android.widget.Toast

object ToastUtils {
    @JvmStatic
    fun showToast(context: Context, text: String, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(context, text, duration).show()
    }

    @JvmStatic
    fun showToast(context: Context, resId: Int, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(context, resId, duration).show()
    }
}
