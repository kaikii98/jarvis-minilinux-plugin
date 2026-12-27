package cn.trumpcard.jarvis.minilinux.aidl;

import cn.trumpcard.jarvis.minilinux.aidl.IMiniLinuxCallback;

interface IJarvisMiniLinuxService {
    String getPluginInfo();
    void bootstrapRuntime(String packagesJson, IMiniLinuxCallback callback);
    void execCommand(String requestId, String command, String workspaceDir, int timeoutMs, String envJson, IMiniLinuxCallback callback);
    boolean cancelCommand(String requestId);
}
