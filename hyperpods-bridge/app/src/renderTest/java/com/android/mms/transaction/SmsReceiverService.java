package com.android.mms.transaction;

import android.content.Context;
import android.net.Uri;

/** Records the native success-row update boundary, without sending or storing anything. */
public final class SmsReceiverService {
    public static boolean rowUpdated = true;
    public static boolean h(Context context, Uri uri, int error) { return rowUpdated; }
}
