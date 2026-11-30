package com.rasel.jsserver;

/** Only ever touched from the :node process (never load this in the UI process). */
public class NodeRunner {
    static {
        System.loadLibrary("node");
        System.loadLibrary("nodehost");
    }

    /** Blocks until Node exits. Call once per process. */
    public static native int startNode(String[] args, String[] env, String logPath, String cwd);
}
