package c53

import android.app.Activity
import com.tencent.mm.replay.OrdinaryCallHost
import com.tencent.pigeon.flutter_voip.AcceptParams
import io.flutter.embedding.engine.plugins.FlutterPlugin.FlutterPluginBinding
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding

class t {
    @JvmField var f: Activity? = null
    @JvmField var m: d53.m? = null
    var originalAttachEntries = 0
    var originalDetachEntries = 0
    fun onAttachedToEngine(binding: FlutterPluginBinding) { originalAttachEntries++ }
    fun onAttachedToActivity(binding: ActivityPluginBinding) { f = binding.activity; originalAttachEntries++ }
    fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { f = binding.activity; originalAttachEntries++ }
    fun onRendered() = Unit
    fun onDetachedFromActivity() { f = null; originalDetachEntries++ }
    fun onDetachedFromActivityForConfigChanges() { f = null; originalDetachEntries++ }
    fun onDetachedFromEngine(binding: FlutterPluginBinding) { originalDetachEntries++ }
    fun accept(params: AcceptParams): Boolean = OrdinaryCallHost.enter(this, 1, params.getNeedSwitchToVoice())
    fun reject(): Boolean = OrdinaryCallHost.enter(this, 2, null)
}
