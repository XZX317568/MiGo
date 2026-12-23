package miuix.core.widget

import android.content.Context
import android.graphics.Rect

/** Test-only host fork. Real scrolling, without inheriting the module's AndroidX class.
 * The inset callback follows java-master 1.85 (OS4.0.25.0); this is not a ROM render. */
open class NestedScrollView(context: Context) : android.widget.ScrollView(context) {
    var aborts = 0
    fun abortAnimatedScroll() { aborts++ }
    fun onContentInsetChanged(inset: Rect) {
        clipToPadding = false
        setPadding(paddingLeft, inset.top, paddingRight, paddingBottom)
    }
}
