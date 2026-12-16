package com.obot.app.ui

import android.os.Build
import android.view.View
import android.view.WindowInsets

internal fun View.applyEdgeToEdgeInsets() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return

    val initialLeft = paddingLeft
    val initialTop = paddingTop
    val initialRight = paddingRight
    val initialBottom = paddingBottom
    setOnApplyWindowInsetsListener { view, insets ->
        val safe = insets.getInsets(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
        )
        view.setPadding(
            initialLeft + safe.left,
            initialTop + safe.top,
            initialRight + safe.right,
            initialBottom + safe.bottom
        )
        insets
    }
    // 保底触发首次分发：监听注册时视图可能尚未 attach，attach 后主动请求一次 insets。
    if (isAttachedToWindow) {
        requestApplyInsets()
    } else {
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                v.requestApplyInsets()
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }
}
