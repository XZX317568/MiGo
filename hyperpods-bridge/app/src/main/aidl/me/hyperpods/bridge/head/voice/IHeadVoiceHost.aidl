package me.hyperpods.bridge.head.voice;

/** Commands are accepted only from the installed HyperPods UID and signing identity. */
interface IHeadVoiceHost {
    String readiness(String outputAddress);
    void speak(String connection, String sessionId, long generation, String outputAddress, String text);
    void listen(String connection, String sessionId, long generation, String outputAddress);
    void cancel(String connection, String sessionId, long generation);
}
