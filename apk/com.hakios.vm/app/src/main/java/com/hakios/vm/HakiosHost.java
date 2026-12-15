package com.hakios.vm;

final class HakiosHost {
    static {
        System.loadLibrary("hakioshost");
    }

    private HakiosHost() {
    }

    /** 1 when this process can open /dev/kvm. */
    static native int kvmOpen();

    /** Bootstub gpu_frame() clear word, B8G8R8A8 little-endian. */
    static native int step3Clear();

    /** Point virtmgr's execl slot at our stand-in. 1 if the library was patched. */
    static native int hookVirtmgr(String nativeLibraryDir);

    /** Text from the last bootstub execution. */
    static native String guestReport();

    /** Clear color written by the executed bootstub, or 0 if it did not halt. */
    static native int guestClear();
}
