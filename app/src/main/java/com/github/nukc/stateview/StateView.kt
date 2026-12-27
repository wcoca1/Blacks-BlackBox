package com.github.nukc.stateview

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar

class StateView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val progressBar = ProgressBar(context).apply {
        layoutParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        visibility = View.GONE
    }

    init {
        addView(progressBar)
        visibility = View.GONE
    }

    fun showLoading() {
        visibility = View.VISIBLE
        progressBar.visibility = View.VISIBLE
    }

    fun showEmpty() {
        progressBar.visibility = View.GONE
        visibility = View.GONE
    }

    fun showContent() {
        progressBar.visibility = View.GONE
        visibility = View.GONE
    }
}
