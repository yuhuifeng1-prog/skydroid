package com.skyphone.overlay.input;

import android.content.AttributionSource;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.UUID;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Started by the user's paired phone. The only connection goes back to its
 * activating app. EOF ends this process. No network listener or command shell.
 */
public final class MouseAgent {
    private final Object input;
    private final Method inject;
    private VirtualDisplay mirrorDisplay;
    private Surface mirrorSurface;
    private IBinder mirrorClient;
    private IBinder.DeathRecipient mirrorDeath;

    MouseAgent() throws Exception {
        Class<?> cls;
        try { cls = Class.forName("android.hardware.input.InputManagerGlobal"); }
        catch (ClassNotFoundException older) { cls = Class.forName("android.hardware.input.InputManager"); }
        input = cls.getMethod("getInstance").invoke(null);
        inject = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
    }

    synchronized boolean startMirror(IBinder client, Surface surface, int width, int height, int densityDpi) {
        stopMirror();
        if (client == null || surface == null || !surface.isValid()) {
            if (surface != null) {
                try { surface.release(); } catch (Throwable ignored) {}
            }
            return false;
        }
        if (width < 16 || width > 8192 || height < 16 || height > 8192 || densityDpi < 1 || densityDpi > 1600) {
            try { surface.release(); } catch (Throwable ignored) {}
            return false;
        }
        VirtualDisplay vd = null;
        IBinder.DeathRecipient death = this::stopMirror;
        boolean linked = false;
        try {
            client.linkToDeath(death, 0);
            linked = true;
            Method create = DisplayManager.class.getMethod(
                "createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
            vd = (VirtualDisplay) create.invoke(null, "skydroid-mirror", width, height, Display.DEFAULT_DISPLAY, surface);
            if (vd == null) throw new IllegalStateException("createVirtualDisplay returned null");
            try { vd.resize(width, height, densityDpi); } catch (Throwable ignored) {}
            mirrorDisplay = vd;
            mirrorSurface = surface;
            mirrorClient = client;
            mirrorDeath = death;
            return true;
        } catch (Throwable t) {
            if (linked) {
                try { client.unlinkToDeath(death, 0); } catch (Throwable ignored) {}
            }
            if (vd != null) {
                try { vd.release(); } catch (Throwable ignored) {}
            }
            try { surface.release(); } catch (Throwable ignored) {}
            return false;
        }
    }

    synchronized boolean resizeMirror(int width, int height, int densityDpi) {
        VirtualDisplay vd = mirrorDisplay;
        if (vd == null || width < 16 || width > 8192 || height < 16 || height > 8192 || densityDpi < 1 || densityDpi > 1600) {
            return false;
        }
        try {
            vd.resize(width, height, densityDpi);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    synchronized void stopMirror() {
        IBinder client = mirrorClient;
        IBinder.DeathRecipient death = mirrorDeath;
        mirrorClient = null;
        mirrorDeath = null;
        if (client != null && death != null) {
            try { client.unlinkToDeath(death, 0); } catch (Throwable ignored) {}
        }
        VirtualDisplay vd = mirrorDisplay;
        mirrorDisplay = null;
        if (vd != null) {
            try { vd.release(); } catch (Throwable ignored) {}
        }
        Surface surf = mirrorSurface;
        mirrorSurface = null;
        if (surf != null) {
            try { surf.release(); } catch (Throwable ignored) {}
        }
    }
    private boolean send(InputEvent event) throws Exception {
        return Boolean.TRUE.equals(inject.invoke(input, event, 1));
    }
    private boolean point(long down, int action, int button, float x, float y, float h, float v) throws Exception {
        MotionEvent.PointerProperties prop = new MotionEvent.PointerProperties();
        prop.id = 0;
        prop.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pos = new MotionEvent.PointerCoords();
        pos.x = x; pos.y = y; pos.pressure = button == 0 ? 0f : 1f;
        if (action == MotionEvent.ACTION_SCROLL) {
            pos.setAxisValue(MotionEvent.AXIS_HSCROLL, h);
            pos.setAxisValue(MotionEvent.AXIS_VSCROLL, v);
        }
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1,
            new MotionEvent.PointerProperties[]{prop}, new MotionEvent.PointerCoords[]{pos},
            0, button, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        try { return send(e); } finally { e.recycle(); }
    }
    private static int number(String s, int min, int max) {
        int i = Integer.parseInt(s);
        if (i < min || i > max) throw new IllegalArgumentException();
        return i;
    }
    // Both transports accept exactly the same bounded input operations.
    boolean request(String line) {
        if (line == null || line.length() > 100) return false;
        if ("PING".equals(line)) return true;
        try {
            String[] p = line.split(" ");
            if (p.length == 5 && p[0].equals("W")) {
                return point(SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL, 0,
                    number(p[1],0,16384), number(p[2],0,16384),
                    number(p[3],-8,8), number(p[4],-8,8));
            }
            return handle(p);
        } catch (Exception e) { return false; }
    }

    private boolean handle(String[] p) throws Exception {
        if (p.length == 2 && p[0].equals("K")) {
            int code = number(p[1], 1, 512);
            if (!(code == 3 || code == 4 || code == 187 || code == 83 ||
                  (code >= 19 && code <= 22) || code == 61 || code == 66 || code == 67)) return false;
            long time = SystemClock.uptimeMillis();
            boolean ok = true;
            for (int a=0; a<=1; a++) {
                ok &= send(new KeyEvent(time, SystemClock.uptimeMillis(), a, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
            }
            return ok;
        }
        if (p.length == 2 && p[0].equals("T")) {
            int c = number(p[1],32,126);
            KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
                .getEvents(new char[]{(char)c});
            if (events == null) return false;
            boolean ok = true;
            for (KeyEvent e : events) { e.setSource(InputDevice.SOURCE_KEYBOARD); ok &= send(e); }
            return ok;
        }
        if (p.length != 6 || !p[0].equals("M")) return false;
        int x=number(p[1],0,16384), y=number(p[2],0,16384);
        int x2=number(p[3],0,16384), y2=number(p[4],0,16384);
        int ms=number(p[5],16,1200);
        long t = SystemClock.uptimeMillis();
        boolean ok = point(t, MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, x,y,0,0);
        float lastX=x, lastY=y;
        try {
            if (ok && (x!=x2 || y!=y2)) {
                int steps=Math.max(2,ms/15);
                for (int i=1;i<=steps && ok;i++) {
                    SystemClock.sleep(ms/steps);
                    lastX=x+(x2-x)*i/(float)steps; lastY=y+(y2-y)*i/(float)steps;
                    ok=point(t,MotionEvent.ACTION_MOVE,MotionEvent.BUTTON_PRIMARY,lastX,lastY,0,0);
                }
            } else if (ok) SystemClock.sleep(ms);
        } finally {
            ok &= point(t,MotionEvent.ACTION_UP,0,lastX,lastY,0,0);
        }
        return ok;
    }
    private static IBinder buildStub(final MouseAgent agent, final int ownerUid) {
        return new IMouse.Stub() {
            private void enforceOwner() {
                if (Binder.getCallingUid() != ownerUid) throw new SecurityException();
            }
            @Override public boolean request(String command) {
                enforceOwner();
                long id = Binder.clearCallingIdentity();
                try { return agent.request(command); } finally { Binder.restoreCallingIdentity(id); }
            }
            @Override public boolean startMirror(
                    IBinder client, Surface surface, int width, int height, int densityDpi) {
                enforceOwner();
                long id = Binder.clearCallingIdentity();
                try { return agent.startMirror(client, surface, width, height, densityDpi); }
                finally { Binder.restoreCallingIdentity(id); }
            }
            @Override public boolean resizeMirror(int width, int height, int densityDpi) {
                enforceOwner();
                long id = Binder.clearCallingIdentity();
                try { return agent.resizeMirror(width, height, densityDpi); }
                finally { Binder.restoreCallingIdentity(id); }
            }
            @Override public void stopMirror() {
                enforceOwner();
                long id = Binder.clearCallingIdentity();
                try { agent.stopMirror(); } finally { Binder.restoreCallingIdentity(id); }
            }
            @Override public void destroy() {
                if (Binder.getCallingUid() == ownerUid || Binder.getCallingUid() == android.os.Process.myUid()) {
                    agent.stopMirror();
                }
            }
        };
    }

    private static void publishBinder(String pkg, int ownerUid, String handoff, IBinder stub) {
        try {
            Class<?> amCls = Class.forName("android.app.ActivityManager");
            Object iam = amCls.getMethod("getService").invoke(null);
            IBinder token = new Binder();
            String authority = pkg + ".binder";
            int userId = ownerUid / 100000;
            Method getCp = iam.getClass().getMethod("getContentProviderExternal",
                String.class, int.class, IBinder.class, String.class);
            Object holder = getCp.invoke(iam, authority, userId, token, "skydroid");
            if (holder == null) return;
            try {
                Field provField = holder.getClass().getField("provider");
                Object provider = provField.get(holder);
                if (provider == null) return;
                AttributionSource src = new AttributionSource.Builder(android.os.Process.myUid())
                    .setPackageName("com.android.shell").build();
                Bundle extras = new Bundle();
                extras.putBinder("mouse", stub);
                Method call = provider.getClass().getMethod("call",
                    AttributionSource.class, String.class, String.class, String.class, Bundle.class);
                call.invoke(provider, src, authority, "bind", handoff, extras);
            } finally {
                try {
                    iam.getClass().getMethod("removeContentProviderExternal", String.class, IBinder.class)
                        .invoke(iam, authority, token);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            // Input transport still operates over the authenticated loopback pipe.
        }
    }

    public static void main(String[] args) throws Exception {
        if (android.os.Process.myUid() != 2000 || (args.length != 1 && args.length != 4)) return;
        int port = number(args[0], 1024, 65535);
        if (Looper.myLooper()==null) Looper.prepareMainLooper();
        // Exchange independent, single-use proofs via the already authenticated ADB stream.
        String agent = UUID.randomUUID().toString();
        String app = UUID.randomUUID().toString();
        try (PrintWriter launch = new PrintWriter(new FileOutputStream(FileDescriptor.out), true)) {
            launch.println("SD2 " + agent + " " + app);
            if (launch.checkError()) return;
        }
        MouseAgent instance = new MouseAgent();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(agent.getBytes(StandardCharsets.US_ASCII));
            byte[] proof = new byte[36];
            new DataInputStream(socket.getInputStream()).readFully(proof);
            if (!java.security.MessageDigest.isEqual(proof, app.getBytes(StandardCharsets.US_ASCII))) return;
            socket.setSoTimeout(0);
            if (args.length == 4) {
                String pkg = args[1];
                int ownerUid = number(args[2], 1000, Integer.MAX_VALUE);
                String handoff = args[3];
                if (pkg.matches("[a-zA-Z0-9._]+") && handoff.length() == 36) {
                    publishBinder(pkg, ownerUid, handoff, buildStub(instance, ownerUid));
                }
            }
            serve(socket, instance);
        } catch (IOException disconnected) { /* Parent app closed the link. */ }
        finally {
            instance.stopMirror();
        }
    }
    private static void serve(Socket socket, MouseAgent agent) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
        out.println("SKYDROID2");
        String line;
        while ((line = in.readLine()) != null && line.length() <= 100) {
            out.println(agent.request(line) ? "OK" : "NO");
        }
    }
}
