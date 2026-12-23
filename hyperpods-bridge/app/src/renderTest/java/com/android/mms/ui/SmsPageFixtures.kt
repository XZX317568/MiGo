package com.android.mms.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import com.android.mms.replay.SmsPageHost as H

open class c1 : y4.a() {
    @JvmField var A0: x3.h? = null
    @JvmField var S: FrameLayout? = null
    @JvmField var T: SizeAwareLinearLayout? = null
    @JvmField var f1 = 0
    @JvmField var originalGroup: RelativeLayout? = null
    @JvmField var composer: EditText? = null
    @JvmField var attachment: ViewStub? = null
    fun Q() = A0
    override fun V0(view: View) {
        d = arguments?.getParcelable("KEY_EXTRA_INTENT")
        S = view.findViewById(0x7f0a019b)
        T = view.findViewById(0x7f0a03e5)
        f1 = d?.getIntExtra("call_slot_id", 0) ?: 0
        if (H.threadAtView) A0 = H.thread
    }
    open fun U0(state: Bundle?) { A0 = H.thread }
    fun A1() { f1 = H.nativeSlot }
    fun Q2(): Int { f1 = H.nativeSlot; return f1 }
    fun y(slot: Int, unused: Int) { if (!H.yReturnsEarly) f1 = slot }
    class o(@JvmField val a: c1) : View.OnClickListener { override fun onClick(v: View?) { a.f1 = H.nativeSlot } }
    class p(@JvmField val a: c1) : View.OnClickListener { override fun onClick(v: View?) { a.f1 = H.nativeSlot } }
    class q(@JvmField val a: c1) : View.OnClickListener { override fun onClick(v: View?) { a.f1 = H.nativeSlot } }
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val context = requireContext()
        return FrameLayout(context).apply {
            id = 0x7f0a019b
            addView(SizeAwareLinearLayout(context).apply {
                id = if (H.foreignLayout) 0x7f0a03e6 else 0x7f0a03e5
                orientation = LinearLayout.VERTICAL
                val group = RelativeLayout(context)
                originalGroup = group
                group.addView(View(context), RelativeLayout.LayoutParams(-1, -1))
                group.addView(ViewStub(context))
                composer = EditText(context).apply { id = 0x7f0a0118; setText("untouched native draft") }
                group.addView(composer, RelativeLayout.LayoutParams(-1, -2).apply { addRule(RelativeLayout.ALIGN_PARENT_BOTTOM) })
                addView(group, LinearLayout.LayoutParams(-1, 0, 1f))
                attachment = ViewStub(context).apply { id = 0x7f0a036f }
                addView(attachment)
            }, FrameLayout.LayoutParams(-1, -1))
        }
    }
}
open class c0 : c1() {
    override fun U0(state: Bundle?) { k3(d?.getLongExtra("thread_id", -1) ?: -1) }
    fun k3(threadId: Long) { H.call(H.method(c0::class.java, "l3", H.longType), this, threadId) }
    fun l3(threadId: Long) { A0 = H.thread }
}
class u2 : c0() {
    override fun V0(view: View) { super.V0(view) }
    override fun U0(state: Bundle?) { super.U0(state) }
    override fun onResume() { H.wrap(H.method(javaClass, "onResume"), this) { super.onResume(); null } }
    override fun onPause() { H.wrap(H.method(javaClass, "onPause"), this) { super.onPause(); null } }
    override fun onStop() { H.wrap(H.method(javaClass, "onStop"), this) { super.onStop(); null } }
    override fun onDestroyView() { H.wrap(H.method(javaClass, "onDestroyView"), this) { super.onDestroyView(); null } }
    override fun onDestroy() { H.wrap(H.method(javaClass, "onDestroy"), this) { super.onDestroy(); null } }
}
