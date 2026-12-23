package com.android.mms.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.FrameLayout
import com.android.mms.replay.SmsPageHost as H

class OnResultRouterActivity : miuix.appcompat.app.AppCompatActivity() {
    public override fun onCreate(savedInstanceState: Bundle?) {
        H.wrap(H.method(javaClass, "onCreate", Bundle::class.java), this, arrayOf(savedInstanceState)) {
            super.onCreate(it[0] as? Bundle)
            if (H.authRequest) {
                val request = Intent("android.app.action.PRIVACY_PASSWORD_CONFIRM_PASSWORD")
                    .setClassName("com.android.settings", "com.android.settings.PrivacyPasswordConfirmLockPattern")
                    .putExtra("android.intent.extra.shortcut.NAME", "com.android.mms").also(H.authIntent)
                val method = if (H.authOverload == 2) javaClass.getMethod("startActivityForResult", Intent::class.java, H.intType)
                    else javaClass.getMethod("startActivityForResult", Intent::class.java, H.intType, Bundle::class.java)
                if (H.authOverload == 2) H.call(method, this, request, H.authRequestCode)
                else H.call(method, this, request, H.authRequestCode, null)
            }
            null
        }
    }
    public override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        H.wrap(H.method(javaClass, "onActivityResult", H.intType, H.intType, Intent::class.java), this,
            arrayOf(requestCode, resultCode, data)) {
            super.onActivityResult(requestCode, resultCode, data)
            if (requestCode == 100 && resultCode == Activity.RESULT_OK) {
                intent.setClassName("com.android.mms", "com.android.mms.ui.PrivateConversationListActivity")
                H.launch(this, intent)
                finish()
            }
            null
        }
    }
}
class PrivateConversationListActivity : x4.a() {
    companion object { @JvmField var d = false; @JvmField var e = false }
    public override fun onCreate(savedInstanceState: Bundle?) {
        H.wrap(H.method(javaClass, "onCreate", Bundle::class.java), this, arrayOf(savedInstanceState)) {
            super.onCreate(savedInstanceState)
            setContentView(FrameLayout(this).apply { id = 0x7f070001 })
            null
        }
    }
    public override fun onNewIntent(intent: Intent) {
        H.wrap(H.method(javaClass, "onNewIntent", Intent::class.java), this, arrayOf(intent)) {
            super.onNewIntent(intent); setIntent(intent); null
        }
    }
    public override fun onDestroy() { super.onDestroy() }
}
class ComposeMessageRouterActivity {
    companion object {
        @JvmStatic fun B(context: Context, threadId: Long): Intent =
            Intent().setClassName("com.android.mms", "com.android.mms.ui.PrivateSingleRecipientConversationActivity")
                .putExtra("thread_id", threadId).putExtra("call_slot_id", H.initialSlot)
        @JvmStatic fun V(context: Context, intent: Intent, options: Bundle?) {
            H.launch(context as Activity, intent, true)
        }
    }
}
class PrivateSingleRecipientConversationActivity :
    com.android.mms.ui.activity.phone.activity.SingleRecipientConversationActivity()
