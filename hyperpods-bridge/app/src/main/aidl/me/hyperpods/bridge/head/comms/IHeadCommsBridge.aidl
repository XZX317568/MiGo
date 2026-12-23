package me.hyperpods.bridge.head.comms;
import me.hyperpods.bridge.head.comms.IHeadCommsHost;
interface IHeadCommsBridge {
    String registerHost(String packageName, IHeadCommsHost host);
    void available(String connection, String target, int kind, boolean requiresUnlock);
    void removed(String connection, String target);
    void unregisterHost(String connection);
    void capabilities(String connection, int installedCapabilities);
    void modernCallState(String connection, int phase, int reason);
    boolean offerPageReply(String connection, String target, String recipientLabel, int simSlot);
}
