package b5

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import com.android.mms.replay.SmsPageHost as H
import androidx.recyclerview.widget.RecyclerView

open class c : androidx.fragment.app.Fragment()
class k0 : c() {
    class e(@JvmField val a: k0) : b5.e.a
}
class BugleConversation(private val thread: Long, private val privateThread: Boolean = true) {
    fun getThreadId() = thread
    fun isPrivate() = privateThread
}
class e(view: View, @JvmField var z: a, @JvmField var x: BugleConversation, val route: String) :
    RecyclerView.ViewHolder(view), View.OnClickListener {
    interface a
    @JvmField var u = false
    override fun onClick(view: View?) {
        val fragment = (z as k0.e).a
        val activity = fragment.requireActivity()
        val factory = if (route == "activity") com.android.mms.ui.ComposeMessageRouterActivity::class.java else u4.u::class.java
        val intent = H.call(H.method(factory, "B", Context::class.java, H.longType), null, activity, x.getThreadId()) as Intent
        H.lastNavigation = intent
        when (route) {
            "activity" -> com.android.mms.ui.ComposeMessageRouterActivity.V(activity, intent, null)
            "fragment" -> H.call(fragment.javaClass.getMethod("startActivity", Intent::class.java), fragment, intent)
            "inline" -> {
                val page = com.android.mms.ui.u2().apply { arguments = Bundle().apply { putParcelable("KEY_EXTRA_INTENT", intent) } }
                H.navigatorPage = page
                activity.supportFragmentManager.beginTransaction().add(0x7f070001, page).commitNow()
            }
            "factory-only" -> Unit
            else -> error("synthetic route failure")
        }
    }
}
