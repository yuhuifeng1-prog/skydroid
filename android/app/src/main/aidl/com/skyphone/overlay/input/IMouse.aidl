package com.skyphone.overlay.input;

import android.os.IBinder;
import android.view.Surface;

interface IMouse {
    boolean request(String command) = 1;
    boolean startMirror(IBinder client, in Surface surface, int width, int height, int densityDpi) = 2;
    boolean resizeMirror(int width, int height, int densityDpi) = 3;
    void stopMirror() = 4;
    void destroy() = 16777114;
}
