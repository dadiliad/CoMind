package com.comind.ai;

/** JNI entry points of libcomindllm (llama.cpp). Strings cross the boundary as UTF-8 bytes. */
final class LlamaBridge {

    interface TokenCallback {
        /** @return false to stop generation */
        boolean onToken(byte[] piece);
    }

    private static boolean loaded;
    private static Throwable loadError;

    static synchronized boolean ensureLoaded() {
        if (loaded) {
            return true;
        }
        if (loadError != null) {
            return false;
        }
        try {
            System.loadLibrary("comindllm");
            loaded = true;
        } catch (Throwable t) {
            loadError = t;
        }
        return loaded;
    }

    static String loadErrorText() {
        return loadError == null ? null : loadError.toString();
    }

    private LlamaBridge() {
    }

    static native long nativeLoad(String path, int nCtx, int nThreads);

    static native void nativeFree(long handle);

    static native void nativeCancel(long handle);

    static native byte[] nativeGenerate(long handle, byte[][] roles, byte[][] contents, byte[] grammar,
                                        int maxTokens, float temperature, TokenCallback callback);
}
