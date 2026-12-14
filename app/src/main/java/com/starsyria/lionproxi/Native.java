package com.starsyria.lionproxi;

public class Native {
    static {
        System.loadLibrary("lionnative");
    }

    public static native String origDst(int fd);
}
