package me.hyperpods.bridge.xposed

import android.content.Context
import me.hyperpods.bridge.IAirPodsControl


/** Operations allowed to an editor. The page retains binding/lifecycle ownership. */
internal interface NativeEditorHost {
    val control: IAirPodsControl?
    fun settingValues(): NativeUiValues? = null
    fun controlSession(): Pair<Long, String>
    fun controlOrRetry(ctx: Context, tag: String? = null, retry: () -> Unit): IAirPodsControl?
    fun nativeEditGuard(ctx: Context, api: IAirPodsControl): () -> Boolean
    fun announceControlUnavailable(ctx: Context, c: IAirPodsControl)
    fun supportedModelCaps(): Set<String>
    fun showDialog(dialog: NativeDialogFactory.HpDialog)
    fun closeOpenNative()
    fun refresh(screen: Any? = null)
}

    internal enum class Feature {
        EAR_DETECTION,
        CONVERSATION,
        ADAPTIVE_VOLUME,
        MULTI_DEVICE,
        AUTO_CONNECT,
        IN_CASE_TONE,
        HEARING_AID;

        val settingId: String? get() = when (this) {
            EAR_DETECTION -> "ear_detection"
            CONVERSATION -> "conversation"
            ADAPTIVE_VOLUME -> "adaptive_volume"
            IN_CASE_TONE -> "in_case_tone"
            HEARING_AID -> "hearing_aid"
            else -> null
        }
    }
