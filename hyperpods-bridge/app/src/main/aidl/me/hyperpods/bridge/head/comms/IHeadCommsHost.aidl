package me.hyperpods.bridge.head.comms;
import android.os.Bundle;
import me.hyperpods.bridge.head.comms.IHeadCommsResult;
import me.hyperpods.bridge.head.comms.IHeadCommsAuthorization;
interface IHeadCommsHost {
    void configure(in Bundle settings);
    boolean isValid(String target);
    void perform(String target, int action, String text, IHeadCommsResult result);
    void cancel(String target);
    void prepareReply(String target, IHeadCommsAuthorization result);
}
