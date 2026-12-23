package xe

import android.view.LayoutInflater
import android.view.View

/** Only the fields/methods observed in the saved ROM dex; no model-selection logic. */
class t(@JvmField var l: View, @JvmField var q: Any?) {
    fun v(inflater: LayoutInflater): View = l
    fun a0(service: Any?, device: Any?) { q = device }
    fun h0(service: Any?) = Unit
    fun Z(service: Any?) = Unit
}
