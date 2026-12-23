package me.hyperpods.bridge.head.voice;
import me.hyperpods.bridge.head.voice.IHeadVoiceHost;

/** Private content travels only across this authenticated, explicitly bound channel. */
interface IHeadVoiceBridge {
    String connect(IHeadVoiceHost host);
    void report(String connection, String sessionId, long generation, int event, String value);
    void disconnect(String connection);
}
