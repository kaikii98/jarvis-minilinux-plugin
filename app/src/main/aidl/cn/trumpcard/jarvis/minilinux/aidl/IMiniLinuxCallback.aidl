package cn.trumpcard.jarvis.minilinux.aidl;

interface IMiniLinuxCallback {
    void onLog(String requestId, String stream, String chunk);
    void onComplete(String requestId, int exitCode, String errorMessage);
}
