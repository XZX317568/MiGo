package miuix.springback.view

import android.content.Context
import android.view.View
import android.widget.FrameLayout

/** Actual Settings copy has no getTarget/getSpringBackMode (unlike the plugin copy).
 * Record its fields/setter only. Spring physics still require the phone. */
open class SpringBackLayout(context: Context) : FrameLayout(context) {
    @JvmField var mTarget: View? = null
    @JvmField var mSpringBackMode = 3
    fun setSpringBackMode(mode: Int) { mSpringBackMode = mode }
}
