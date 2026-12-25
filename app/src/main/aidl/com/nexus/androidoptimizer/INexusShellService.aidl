package com.nexus.androidoptimizer;

interface INexusShellService {
    void destroy() = 16777114;
    String runCommand(String cmd, int timeoutSec) = 1;
    int getUid() = 2;
}
