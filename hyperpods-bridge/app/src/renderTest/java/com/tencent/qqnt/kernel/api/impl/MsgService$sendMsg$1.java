package com.tencent.qqnt.kernel.api.impl;

import com.tencent.qqnt.kernel.nativeinterface.IOperateCallback;
import com.tencent.qqnt.kernel.nativeinterface.MsgElement;
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact;
import com.tencent.qqnt.replay.Patched;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayList;
import java.util.HashMap;

/** Java preserves the host's typed invoke return (kotlin.Unit, not JVM void). */
public final class MsgService$sendMsg$1 extends Patched {
    public final MsgService this$0;
    public Contact $peer;
    public ArrayList<MsgElement> $msgElements;
    public final HashMap<Integer, Object> attributes;
    public long $msgId;
    public MsgService$sendMsg$1(MsgService service, Contact peer, ArrayList<MsgElement> elements,
                               HashMap<Integer, Object> attributes, long id) {
        this.this$0 = service; this.$peer = peer; this.$msgElements = elements;
        this.attributes = attributes; this.$msgId = id;
    }
    public kotlin.Unit invoke(IOperateCallback callback) {
        if (this$0.getBeforeNative() != null) this$0.getBeforeNative().invoke();
        XposedHelpers.callMethod(this$0.getService(), "sendMsg", $msgId, $peer, $msgElements, attributes, callback);
        return kotlin.Unit.INSTANCE;
    }
}
