package y4
import android.content.Intent
import android.os.Bundle
import android.view.View
import com.android.mms.replay.SmsPageHost as H
open class a : miuix.appcompat.app.q0() {
    @JvmField var d: Intent? = null
    @JvmField var e: View? = null
    open fun V0(view: View) = Unit
    fun onViewInflated(view: View, state: Bundle?) { e = view }
    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        onViewInflated(view, state)
        H.call(H.method(javaClass, "V0", View::class.java), this, view)
    }
    override fun onActivityCreated(state: Bundle?) {
        super.onActivityCreated(state)
        if (H.initializeAtActivityCreated) H.call(H.method(javaClass, "U0", Bundle::class.java), this, state)
    }
}
