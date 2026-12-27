package net.brawlonline.emissary;

import java.io.IOException;

/** The desktop launcher's backend, libbrawlbackend.so (brawlonline.net launcher/src-tauri/android-backend jni_api.rs). */
final class BackendNative {
    private BackendNative() {}

    /** Called from threads of the library's. */
    interface Listener {
        /** An event for the page. */
        void onEvent(String channel, String payloadJson);
        void onLog(String level, String line);
        /** Something only the app can do: its answer as JSON. What it throws is the error the player is told. */
        String ask(String what, String withJson) throws Exception;
    }

    /** Once a process. */
    static native void start(String startJson, Listener listener) throws IOException;
    /** A call's answer as JSON, or null: the backend knows no such call. */
    static native String invoke(String name, String payloadJson) throws IOException;
    static native void gameEnded(long run, long code);
    /** Writes what is still on its way to the settings file. */
    static native void save();
}
