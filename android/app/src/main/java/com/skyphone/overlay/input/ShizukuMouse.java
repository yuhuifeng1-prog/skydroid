package com.skyphone.overlay.input;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.view.Surface;

/** Created only by Shizuku v13+ in a separate, non-daemon user service. */
public final class ShizukuMouse extends IMouse.Stub {
    private final int owner;
    private final MouseAgent mouse;

    public ShizukuMouse(Context context) throws Exception {
        owner = context.getApplicationInfo().uid;
        mouse = new MouseAgent();
    }

    private void enforceOwner() {
        if (Binder.getCallingUid() != owner) throw new SecurityException();
    }

    @Override public synchronized boolean request(String command) {
        enforceOwner();
        long identity = Binder.clearCallingIdentity();
        try {
            return mouse.request(command);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public synchronized boolean startMirror(
            IBinder client, Surface surface, int width, int height, int densityDpi) {
        enforceOwner();
        long identity = Binder.clearCallingIdentity();
        try {
            return mouse.startMirror(client, surface, width, height, densityDpi);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public synchronized boolean resizeMirror(int width, int height, int densityDpi) {
        enforceOwner();
        long identity = Binder.clearCallingIdentity();
        try {
            return mouse.resizeMirror(width, height, densityDpi);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public synchronized void stopMirror() {
        enforceOwner();
        long identity = Binder.clearCallingIdentity();
        try {
            mouse.stopMirror();
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public void destroy() {
        if (Binder.getCallingUid() == Process.myUid()) {
            mouse.stopMirror();
            System.exit(0);
        }
    }
}
