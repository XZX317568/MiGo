package com.android.mms.ui;

import android.content.Intent;
import java.util.function.Consumer;

/** The test controls the native body and its scheduling; the production before/after hooks run. */
public final class NoConfirmationSendService {
    public int entries;
    public Consumer<Intent> body;
    public void onHandleIntent(Intent intent) { entries++; if (body != null) body.accept(intent); }
    public void b(String address, int slot, String text, boolean useMx) {}
}
