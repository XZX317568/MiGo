package td;

import android.content.Context;
import android.content.Intent;

public final class a extends b {
    public a(long threadId, x3.a contact) { super(threadId, contact); e = true; }
    public final Intent a(Context context, b thread) {
        return new Intent().setClassName("com.android.mms", "com.android.mms.ui.OnResultRouterActivity")
            .putExtra("thread_id", thread.a).putExtra("threadId", thread.a)
            .putExtra("key_is_pending_private_conv", thread.e);
    }
}
