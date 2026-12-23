package g5;

import android.content.Context;
import android.net.Uri;

/** Fixed-version SIM and insertion API recorder; contains no reply authorization logic. */
public final class o0 {
    public static String a = "recorded_slot_key";
    public static boolean slotPresent = true;
    public static final java.util.Map<Integer, Boolean> slotOverrides = new java.util.HashMap<>();
    public static Uri nextUri;
    public static boolean R(int slot) { return slotOverrides.getOrDefault(slot, slotPresent); }
    public static Uri b(Context context, Uri collection, String address, String body,
                        Long date, boolean report, long threadId, long subscriptionId) { return nextUri; }
    public static Uri c(Context context, Uri collection, String address, String body,
                        Long date, boolean report, long threadId, long subscriptionId) { return nextUri; }
}
