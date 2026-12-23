package com.android.mms.ui.activity.phone.activity
import android.content.Intent
import com.android.mms.replay.SmsPageHost as H
open class SingleRecipientConversationActivity : v4.b() {
    public override fun onNewIntent(intent: Intent) {
        H.wrap(H.method(SingleRecipientConversationActivity::class.java, "onNewIntent", Intent::class.java),
            this, arrayOf(intent)) {
            super.onNewIntent(intent); setIntent(intent); null
        }
    }
}
