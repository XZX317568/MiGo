package com.android.mms.transaction;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import com.android.mms.replay.SmsPageHost;

public final class n {
    public static final class d {}
    public static void b(Context context, Intent first, Intent second, String text0, int value0,
        boolean flag0, boolean flag1, CharSequence text1, long value1, String text2, td.a source,
        int value2, int finalSlot, Uri uri, com.miui.smsextra.sdk.ItemExtra extra, d callback) {
        SmsPageHost.build(context, source, finalSlot);
    }
    public static void y(int notificationId, Notification notification, int slot, td.b thread, long messageId) {
        SmsPageHost.publish(notificationId, notification);
    }
}
