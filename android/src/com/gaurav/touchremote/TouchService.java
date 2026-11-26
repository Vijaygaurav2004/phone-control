package com.gaurav.touchremote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.GestureDescription.StrokeDescription;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Touch injection without adb, root or developer options.
 *
 * INJECT_EVENTS is signature-level and unavailable to normal apps, so the only
 * user-grantable route is an AccessibilityService. The user enables it once in
 * Settings → Accessibility; that is a permission, not a developer setting.
 *
 * Two framework facts shape this class:
 *
 *  1. dispatchGesture() CANCELS whatever gesture is in flight — including the
 *     user's own finger. Gestures therefore have to be strictly serialised:
 *     dispatch one, wait for its callback, then dispatch the next.
 *  2. A stroke built with willContinue=true leaves its pointer DOWN afterwards.
 *     The continuation must come from that exact StrokeDescription via
 *     continueStroke(), and only after the previous segment completed. That is
 *     what makes click-and-drag from the Mac possible at all.
 *
 * It also unlocks the phone from the Mac. The lock-screen bouncer is
 * FLAG_SECURE, so the mirror shows black there; instead the user draws their
 * pattern (or types their PIN) on the Mac, and this service draws it on the
 * real bouncer. The credential arrives in one UNLOCK line, lives only in the
 * request object until that request ends, and is never logged or stored.
 */
public class TouchService extends AccessibilityService {

    private static volatile TouchService instance;
    public static TouchService get() { return instance; }
    public static boolean isLive() { return instance != null; }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Job> queue = new ArrayDeque<>();

    private boolean busy;
    private Job current;                // the job whose gesture is in flight
    private GestureDescription inFlight; // its gesture, to ignore stale callbacks
    private long busyUntil;             // uptime by which its callback is overdue
    private StrokeDescription held;     // non-null while a pointer is down
    private int screenW = 1080, screenH = 2400;

    // How a queued gesture ended, for jobs that want to know.
    private static final int DONE = 0, CANCELLED = 1, SKIPPED = 2, REFUSED = 3;

    private interface Job {
        GestureDescription build();
        /** Called exactly once, on the main thread, when the job is over. */
        default void finished(int outcome) {}
        /** Part of an unlock: never logged in detail, and the only kind of
         *  job let through while an unlock is running. */
        default boolean secret() { return false; }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            setServiceInfo(info);
        }
        measureScreen();
        instance = this;
        // Unlocking has to work when nothing else of ours is running — the
        // phone is locked, so the main screen is usually not open. start() is
        // idempotent and keeps any host another part already found.
        Link.get().start(getSharedPreferences("touchremote", MODE_PRIVATE).getString("host", null));
        Link.get().setTouchListener(linkListener);
        watchLock(true);
        Link.get().sendLine("LOG touch injector live " + screenW + "x" + screenH);
        Link.get().sendLine("TOUCH ready");
    }

    @Override public boolean onUnbind(Intent intent) {
        shutdown();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() { shutdown(); super.onDestroy(); }

    /** Idempotent: onUnbind and onDestroy both land here. */
    private void shutdown() {
        instance = null;
        Link.get().setTouchListener(null);
        watchLock(false);
        if (op != null) {
            Unlock u = op;
            op = null;
            u.wipe();
            Link.get().sendLine(u.probe ? "PATPROBE none" : "UNLOCK fail no-touch");
        }
        main.removeCallbacksAndMessages(null);
        queue.clear();
        busy = false;
        current = null;
        inFlight = null;
        held = null;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }
    @Override public void onInterrupt() { }

    private void measureScreen() {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
    }

    public int width()  { return screenW; }
    public int height() { return screenH; }

    // ---------------------------------------------------------------- the queue

    private final GestureResultCallback callback = new GestureResultCallback() {
        @Override public void onCompleted(GestureDescription g) {
            if (g != inFlight) return;      // late answer for a gesture given up on
            Job j = current; current = null; busy = false; inFlight = null;
            if (j != null) j.finished(DONE);
            drain();
        }
        @Override public void onCancelled(GestureDescription g) {
            if (g != inFlight) return;
            Job j = current; current = null; busy = false; inFlight = null; held = null;
            if (j != null) j.finished(CANCELLED);
            drain();
        }
    };

    /** The in-flight gesture's callback is long overdue — the injector lost it. */
    private boolean gestureLost() {
        return busy && SystemClock.uptimeMillis() > busyUntil;
    }

    /** Give up on a lost callback so the queue (and unlocks) can move again. */
    private void unstick() {
        Job j = current;
        current = null; busy = false; inFlight = null; held = null;
        Link.get().sendLine("LOG gesture callback lost; queue reset");
        if (j != null) j.finished(CANCELLED);
        drain();
    }

    private void post(final Job job) {
        main.post(() -> {
            // While the lock screen is being drawn on, a stray tap from the Mac
            // would cancel the pattern mid-stroke. Drop it.
            if (op != null && !job.secret()) return;
            enqueue(job);
        });
    }

    /** Main thread only. */
    private void enqueue(Job job) {
        if (gestureLost()) unstick();
        // A stalled link must not let the queue grow without bound.
        if (queue.size() > 48) {
            Job dropped = queue.poll();
            if (dropped != null) dropped.finished(SKIPPED);
        }
        queue.add(job);
        drain();
    }

    private void drain() {
        while (!busy && !queue.isEmpty()) {
            Job job = queue.poll();
            GestureDescription g;
            try {
                g = job.build();
            } catch (RuntimeException e) {
                // Out-of-bounds coordinates, zero duration, continueStroke() on a
                // stroke that was not willContinue — all throw rather than fail soft.
                // An unlock gesture's details stay off the wire, always.
                Link.get().sendLine(job.secret() ? "LOG unlock gesture rejected"
                                                 : "LOG gesture rejected: " + e);
                held = null;
                job.finished(SKIPPED);
                continue;
            }
            if (g == null) { job.finished(SKIPPED); continue; }
            busy = true;
            current = job;
            inFlight = g;
            long span = 0;
            for (int i = 0; i < g.getStrokeCount(); i++) {
                StrokeDescription s = g.getStroke(i);
                span = Math.max(span, s.getStartTime() + s.getDuration());
            }
            busyUntil = SystemClock.uptimeMillis() + span + 3_000;
            if (!dispatchGesture(g, callback, main)) {
                // False means not connected, or canPerformGestures was never
                // granted. No callback will arrive, so don't wait for one.
                busy = false;
                current = null;
                inFlight = null;
                held = null;
                Link.get().sendLine("LOG dispatchGesture refused");
                job.finished(REFUSED);
            }
        }
    }

    private float clampX(float x) { return Math.max(0, Math.min(screenW - 1, x)); }
    private float clampY(float y) { return Math.max(0, Math.min(screenH - 1, y)); }

    private static Path pathOf(float x1, float y1, float x2, float y2) {
        Path p = new Path();
        p.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) p.lineTo(x2, y2); else p.lineTo(x1 + 0.5f, y1);
        return p;
    }

    // ---------------------------------------------------------------- gestures

    public void tap(final float x, final float y) {
        post(() -> {
            Path p = pathOf(clampX(x), clampY(y), clampX(x), clampY(y));
            return new GestureDescription.Builder()
                    .addStroke(new StrokeDescription(p, 0, 60)).build();
        });
    }

    public void longPress(final float x, final float y) {
        post(() -> {
            Path p = pathOf(clampX(x), clampY(y), clampX(x), clampY(y));
            return new GestureDescription.Builder()
                    .addStroke(new StrokeDescription(p, 0, 650)).build();
        });
    }

    public void swipe(final float x1, final float y1, final float x2, final float y2, final int ms) {
        post(() -> {
            Path p = pathOf(clampX(x1), clampY(y1), clampX(x2), clampY(y2));
            int dur = Math.max(20, Math.min(30_000, ms));
            return new GestureDescription.Builder()
                    .addStroke(new StrokeDescription(p, 0, dur)).build();
        });
    }

    /** Press and hold — the start of a drag from the Mac. */
    public void down(final float x, final float y) {
        post(() -> {
            Path p = pathOf(clampX(x), clampY(y), clampX(x), clampY(y));
            held = new StrokeDescription(p, 0, 80, true);   // willContinue
            return new GestureDescription.Builder().addStroke(held).build();
        });
    }

    /** Continue the held stroke. Must come from the previous StrokeDescription. */
    public void moveTo(final float x, final float y) {
        post(() -> {
            if (held == null) return null;
            Path p = pathOf(clampX(x), clampY(y), clampX(x), clampY(y));
            held = held.continueStroke(p, 0, 40, true);
            return new GestureDescription.Builder().addStroke(held).build();
        });
    }

    /** Release — the final segment has willContinue = false. */
    public void up(final float x, final float y) {
        post(() -> {
            if (held == null) return null;
            Path p = pathOf(clampX(x), clampY(y), clampX(x), clampY(y));
            StrokeDescription last = held.continueStroke(p, 0, 40, false);
            held = null;
            return new GestureDescription.Builder().addStroke(last).build();
        });
    }

    /**
     * One continuous stroke through every point in xy (x0,y0,x1,y1,…) — what
     * a lock pattern is. Goes through the same serialised queue as the rest.
     */
    public void drawPolyline(final float[] xy, final int ms) {
        final float[] copy = xy.clone();
        post(() -> polyline(copy, ms));
    }

    /** Builds the gesture and wipes the points: they may be someone's pattern. */
    private GestureDescription polyline(float[] xy, int ms) {
        try {
            if (xy.length < 4 || (xy.length & 1) != 0) return null;
            Path p = new Path();
            p.moveTo(clampX(xy[0]), clampY(xy[1]));
            for (int i = 2; i < xy.length; i += 2) p.lineTo(clampX(xy[i]), clampY(xy[i + 1]));
            int dur = Math.max(50, Math.min(30_000, ms));
            return new GestureDescription.Builder()
                    .addStroke(new StrokeDescription(p, 0, dur)).build();
        } finally {
            Arrays.fill(xy, 0f);
        }
    }

    // ---------------------------------------------------------------- keys & text

    public void back()    { global(GLOBAL_ACTION_BACK); }
    public void home()    { global(GLOBAL_ACTION_HOME); }
    public void recents() { global(GLOBAL_ACTION_RECENTS); }

    public void notifications() { global(GLOBAL_ACTION_NOTIFICATIONS); }

    /**
     * Keys skip the gesture queue, so they need the unlock gate of their own:
     * a BACK or HOME while an unlock runs would dismiss the bouncer under it.
     */
    private void global(final int action) {
        main.post(() -> { if (op == null) performGlobalAction(action); });
    }

    /**
     * Type into whatever is focused. ACTION_SET_TEXT replaces the whole field,
     * so the existing text is read first and the new text appended — otherwise
     * every keystroke would wipe what came before it.
     */
    public void type(final String text) {
        main.post(() -> {
            if (op != null) return;          // nothing else touches the screen mid-unlock
            AccessibilityNodeInfo node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null) {
                Link.get().sendLine("LOG no focused text field");
                return;
            }
            CharSequence existing = node.getText();
            String combined = (existing == null ? "" : existing.toString()) + text;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, combined);
            boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (!ok) Link.get().sendLine("LOG SET_TEXT refused");
            node.recycle();
        });
    }

    /** Backspace: rewrite the focused field one character shorter. */
    public void backspace() {
        main.post(() -> {
            if (op != null) return;
            AccessibilityNodeInfo node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (node == null) return;
            CharSequence existing = node.getText();
            if (existing == null || existing.length() == 0) { node.recycle(); return; }
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    existing.subSequence(0, existing.length() - 1));
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            node.recycle();
        });
    }

    // ---------------------------------------------------------------- lock state

    /** Hears only the lock-screen verbs; everything else is MainActivity's. */
    private final Link.Listener linkListener = new Link.Listener() {
        public void onLine(final String line) {
            if (line.startsWith("UNLOCK ") || line.equals("PATPROBE") || line.equals("LOCKQ")) {
                main.post(() -> fromMac(line));
            }
        }
        public void onState(boolean up, String host) {
            // Delayed: Link clears its send queue just after announcing "up".
            if (up) { main.removeCallbacks(announceLock); main.postDelayed(announceLock, 400); }
        }
    };

    private int lastLock = -1;                       // -1 unknown, else 0/1 as last sent
    private boolean lockWatching;
    private final Runnable announceLock = () -> checkLock(true);
    private final Runnable recheckLock = () -> checkLock(false);

    private boolean locked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    /** Sends "LOCK x" when it changed — or always, when forced. */
    private void checkLock(boolean force) {
        int now = locked() ? 1 : 0;
        if (!force && now == lastLock) return;
        lastLock = now;
        Link.get().sendLine("LOCK " + now);
    }

    /**
     * The keyguard often locks seconds after the screen goes off (the "lock
     * after" delay, Smart Lock), and nothing is broadcast when it does, so
     * every screen event also schedules a few re-checks.
     */
    private final BroadcastReceiver screenEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            checkLock(false);
            // The CPU usually suspends soon after SCREEN_OFF, and Handler delays
            // count uptime, which stops while suspended. So: stay awake just long
            // enough for the 1 s look, and do the later ones with wakeup alarms.
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) holdAwake(1_500);
            main.removeCallbacks(recheckLock);
            main.postDelayed(recheckLock, 1_000);
            scheduleRecheck(0);
        }
    };

    /** Re-checks after a screen event, on the elapsed-realtime (sleep-counting) clock. */
    private static final long[] RECHECK_AT = {5_000, 30_000, 65_000};
    private int recheckStep;
    private PowerManager.WakeLock awake;

    private final AlarmManager.OnAlarmListener recheckAlarm = () -> {
        holdAwake(3_000);            // let a "LOCK 1" reach the socket before sleeping again
        checkLock(false);
        scheduleRecheck(recheckStep + 1);
    };

    /**
     * Inexact wakeup alarm with a listener: needs no exact-alarm permission.
     * Gaps under 10 s are not batched, so the 5 s look (the common "lock after"
     * delay) is on time; the later ones may drift by some seconds, and Doze can
     * defer them further — then LOCK 1 arrives with the next screen event.
     */
    private void scheduleRecheck(int step) {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(recheckAlarm);
        recheckStep = step;
        if (step >= RECHECK_AT.length) return;
        long gap = RECHECK_AT[step] - (step == 0 ? 0 : RECHECK_AT[step - 1]);
        try {
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + gap,
                    "touchremote:lockcheck", recheckAlarm, main);
        } catch (RuntimeException e) {
            // Too many alarms or a vendor quirk: fall back to the uptime clock.
            main.postDelayed(recheckLock, gap);
        }
    }

    /** A short, self-expiring partial wakelock. */
    private void holdAwake(long ms) {
        if (awake == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            awake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "touchremote:lockcheck");
            awake.setReferenceCounted(false);
        }
        awake.acquire(ms);
    }

    private void watchLock(boolean on) {
        if (on == lockWatching) return;
        if (on) {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            // Protected system broadcasts: delivered even to a not-exported receiver.
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenEvents, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(screenEvents, f);
            lockWatching = true;
            lastLock = locked() ? 1 : 0;
        } else {
            try { unregisterReceiver(screenEvents); } catch (Exception ignored) {}
            main.removeCallbacks(recheckLock);
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(recheckAlarm);
            if (awake != null && awake.isHeld()) awake.release();
            lockWatching = false;
        }
    }

    // ---------------------------------------------------------------- unlock

    /** One lock-screen request. Holds the credential only until it ends. */
    private static final class Unlock {
        final boolean probe;     // PATPROBE: find the pad, draw nothing
        int[] cells;             // pattern, 1..9 row-major
        int[] digits;            // PIN, 0..9
        long deadline;
        boolean swiped, bouncerSeen, refused;
        String lastWhere;        // where the pad was on the previous look
        Unlock(boolean probe) { this.probe = probe; }
        void wipe() {
            if (cells != null) Arrays.fill(cells, 0);
            if (digits != null) Arrays.fill(digits, 0);
            cells = null;
            digits = null;
        }
    }

    private Unlock op;           // non-null while a request runs; main thread only
    private final Runnable pollStep = this::pollBouncer;
    private final Runnable verifyStep = this::verify;
    private final Runnable watchdogStep = this::watchdog;

    /**
     * Hard cap on one request. Worst real case is ~11 s (3 s poll, swipe and
     * 2.3 s more, a 1.4 s stroke or 16 PIN taps, 2.5 s verify); past that the
     * gesture never ran or its callback was lost, and without this `op` would
     * stay set for good: every UNLOCK "busy", every Mac tap dropped.
     */
    private static final long WATCHDOG_MS = 13_000;

    private void watchdog() {
        Unlock u = op;
        if (u == null) return;
        boolean lost = gestureLost();
        String reply;
        if (!locked())      reply = u.probe ? "PATPROBE none" : "UNLOCK ok";
        else if (u.probe)   reply = "PATPROBE none";
        else if (lost || u.refused) reply = "UNLOCK fail no-touch";   // the injector is stuck
        else if (busy)      reply = "UNLOCK fail busy";      // a long Mac gesture still holds the queue
        else                reply = "UNLOCK fail wrong";
        end(reply);
        // After end(): its queued taps are gone, so the reset can't replay them.
        if (lost) unstick();
    }

    private void fromMac(String line) {
        if (line.equals("LOCKQ")) { checkLock(true); return; }
        Unlock u = line.equals("PATPROBE") ? new Unlock(true) : parseUnlock(line);
        // Never echo the line back: it carries the pattern / PIN.
        if (u == null) { Link.get().sendLine("UNLOCK fail bad-request"); return; }
        if (op != null) { u.wipe(); Link.get().sendLine("UNLOCK fail busy"); return; }
        if (!locked()) {
            u.wipe();
            checkLock(false);
            Link.get().sendLine(u.probe ? "PATPROBE none" : "UNLOCK ok already");
            return;
        }

        op = u;
        // Nothing else may touch the screen now: drop queued gestures and let
        // go of any held pointer (the next dispatch cancels it).
        for (Job j : queue) j.finished(SKIPPED);
        queue.clear();
        held = null;
        try {
            UnlockActivity.show(this);
        } catch (RuntimeException e) {
            Link.get().sendLine("LOG unlock: could not ask for the bouncer");
        }
        u.deadline = SystemClock.uptimeMillis() + 3_000;
        main.postDelayed(pollStep, 150);
        main.postDelayed(watchdogStep, WATCHDOG_MS);
    }

    /**
     * Strict: "UNLOCK PAT 1-5-9-6" (4..9 distinct cells 1-9) or
     * "UNLOCK PIN 1234" (4..16 digits). Anything else is null.
     */
    private static Unlock parseUnlock(String line) {
        if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
        if (line.startsWith("UNLOCK PAT ")) {
            String s = line.substring(11);
            int len = s.length();
            if (len < 7 || len > 17 || (len & 1) == 0) return null;
            int[] cells = new int[(len + 1) / 2];
            boolean[] seen = new boolean[10];
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                boolean ok = (i & 1) == 1 ? c == '-' : (c >= '1' && c <= '9' && !seen[c - '0']);
                if (!ok) { Arrays.fill(cells, 0); return null; }
                if ((i & 1) == 0) { seen[c - '0'] = true; cells[i / 2] = c - '0'; }
            }
            Unlock u = new Unlock(false);
            u.cells = cells;
            return u;
        }
        if (line.startsWith("UNLOCK PIN ")) {
            String s = line.substring(11);
            int len = s.length();
            if (len < 4 || len > 16) return null;
            int[] digits = new int[len];
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') { Arrays.fill(digits, 0); return null; }
                digits[i] = c - '0';
            }
            Unlock u = new Unlock(false);
            u.digits = digits;
            return u;
        }
        return null;
    }

    /** Wait for the bouncer; nudge it up with a swipe once if it won't come. */
    private void pollBouncer() {
        Unlock u = op;
        if (u == null) return;
        if (!locked()) { end(u.probe ? "PATPROBE none" : "UNLOCK ok"); return; }
        Bouncer b = scan();
        if (b.seen) u.bouncerSeen = true;
        long now = SystemClock.uptimeMillis();
        if (b.hasPattern() || b.hasPin()) {
            // The bouncer slides in. Draw only once two looks agree on where
            // the pad is (or time is up), not onto a moving target.
            String where = b.hasPattern() ? b.pattern.flattenToString() : b.keys[5].flattenToString();
            if (where.equals(u.lastWhere) || now >= u.deadline + 1_000) { onBouncer(u, b); return; }
            u.lastWhere = where;
            main.postDelayed(pollStep, 200);
            return;
        }
        u.lastWhere = null;
        if (now < u.deadline) { main.postDelayed(pollStep, 150); return; }
        if (!u.swiped) {
            u.swiped = true;
            // Our invisible window must not be what the swipe lands on. finish()
            // is asynchronous: until the activity's exit transition is done it
            // still occludes the keyguard, and a swipe sent now would hit nothing.
            boolean wasUp = UnlockActivity.dismiss();
            main.postDelayed(() -> swipeUp(u), wasUp ? 600 : 0);
            return;
        }
        if (u.probe) end("PATPROBE none");
        else end(u.bouncerSeen ? "UNLOCK fail no-view" : "UNLOCK fail no-bouncer");
    }

    /** The one nudge: swipe up on the lock screen, then look again for ~2 s. */
    private void swipeUp(final Unlock u) {
        if (op != u) return;
        // The pad may have come up on its own meanwhile; a swipe across it would
        // be scribbled as a (wrong) pattern, so look first.
        Bouncer b = scan();
        if (b.seen) u.bouncerSeen = true;
        boolean pad = b.hasPattern() || b.hasPin();
        if (!pad) {
            final float x = screenW / 2f, y1 = screenH * 0.85f, y2 = screenH * 0.30f;
            enqueue(new Job() {
                public GestureDescription build() {
                    if (op != u) return null;
                    return new GestureDescription.Builder()
                            .addStroke(new StrokeDescription(pathOf(x, y1, x, y2), 0, 250)).build();
                }
                public boolean secret() { return true; }
            });
        }
        u.deadline = SystemClock.uptimeMillis() + 2_300;
        main.postDelayed(pollStep, pad ? 0 : 400);
    }

    private void onBouncer(final Unlock u, Bouncer b) {
        if (u.probe) {
            if (b.hasPattern()) {
                Rect r = b.pattern;
                end("PATPROBE pattern " + r.left + " " + r.top + " " + r.right + " " + r.bottom
                        + " " + (b.cells.size() == 9 ? "children" : "grid"));
            } else {
                end("PATPROBE pin " + b.keyCount);
            }
            return;
        }

        if (u.cells != null) {
            if (!b.hasPattern()) { end("UNLOCK fail no-view"); return; }
            float[] centers = cellCenters(b);
            int n = u.cells.length;
            final float[] xy = new float[n * 2];
            for (int i = 0; i < n; i++) {
                int c = u.cells[i] - 1;
                xy[2 * i] = centers[2 * c];
                xy[2 * i + 1] = centers[2 * c + 1];
            }
            Arrays.fill(centers, 0f);
            final int ms = Math.max(300, Math.min(3000, 250 + 140 * (n - 1)));
            enqueue(new Job() {
                public GestureDescription build() {
                    if (op != u) { Arrays.fill(xy, 0f); return null; }
                    return polyline(xy, ms);
                }
                public void finished(int outcome) {
                    Arrays.fill(xy, 0f);      // in case it was skipped unbuilt
                    afterGesture(u, outcome, true);
                }
                public boolean secret() { return true; }
            });
            return;
        }

        // PIN: every digit the user typed needs its key on screen.
        if (!b.hasPin()) { end("UNLOCK fail no-view"); return; }
        int n = u.digits.length;
        for (int i = 0; i < n; i++) {
            Rect k = b.keys[u.digits[i]];
            final float x = k.exactCenterX(), y = k.exactCenterY();
            final boolean last = i == n - 1 && b.enter == null;
            enqueue(tapJob(u, x, y, false, last));
        }
        if (b.enter != null) {
            // Auto-confirming PINs unlock on the last digit; then "enter" would
            // land on the home screen, so that tap re-checks first.
            enqueue(tapJob(u, b.enter.exactCenterX(), b.enter.exactCenterY(), true, true));
        }
    }

    /** One key press, ~100 ms after the previous one. */
    private Job tapJob(final Unlock u, final float x, final float y,
                       final boolean onlyIfLocked, final boolean last) {
        return new Job() {
            public GestureDescription build() {
                if (op != u || (onlyIfLocked && !locked())) return null;
                Path p = pathOf(clampX(x), clampY(y), clampX(x), clampY(y));
                return new GestureDescription.Builder()
                        .addStroke(new StrokeDescription(p, 40, 60)).build();
            }
            public void finished(int outcome) { afterGesture(u, outcome, last); }
            public boolean secret() { return true; }
        };
    }

    private void afterGesture(final Unlock u, int outcome, boolean last) {
        if (outcome == REFUSED) u.refused = true;
        if (!last) return;
        // Posted, not inline: we are inside the queue's own callback.
        main.post(() -> {
            if (op != u) return;
            u.deadline = SystemClock.uptimeMillis() + 2_500;
            verify();
        });
    }

    /** Did it take? The keyguard goes away within a moment of a right pattern. */
    private void verify() {
        Unlock u = op;
        if (u == null) return;
        if (!locked()) { end("UNLOCK ok"); return; }
        if (SystemClock.uptimeMillis() < u.deadline) { main.postDelayed(verifyStep, 150); return; }
        end(u.refused ? "UNLOCK fail no-touch" : "UNLOCK fail wrong");
    }

    /** Ends the request: forget the credential, then say how it went. */
    private void end(String reply) {
        Unlock u = op;
        op = null;
        main.removeCallbacks(pollStep);
        main.removeCallbacks(verifyStep);
        main.removeCallbacks(watchdogStep);
        if (u != null) u.wipe();
        // Any of its gestures still waiting in the queue are void now.
        java.util.Iterator<Job> it = queue.iterator();
        while (it.hasNext()) { Job j = it.next(); if (j.secret()) { it.remove(); j.finished(SKIPPED); } }
        Link.get().sendLine(reply);
        checkLock(false);
    }

    /** The 9 cell centres (x,y each), row-major: the view's own cells if it
     *  exposes them, else a 3×3 grid over its bounds. */
    private static float[] cellCenters(Bouncer b) {
        float[] out = new float[18];
        if (b.cells.size() == 9) {
            List<Rect> cells = new ArrayList<>(b.cells);
            cells.sort((p, q) -> Integer.compare(p.centerY(), q.centerY()));
            for (int row = 0; row < 3; row++) {
                List<Rect> r = cells.subList(row * 3, row * 3 + 3);
                r.sort((p, q) -> Integer.compare(p.centerX(), q.centerX()));
            }
            for (int i = 0; i < 9; i++) {
                out[2 * i] = cells.get(i).exactCenterX();
                out[2 * i + 1] = cells.get(i).exactCenterY();
            }
        } else {
            Rect r = b.pattern;
            float cw = r.width() / 3f, ch = r.height() / 3f;
            for (int i = 0; i < 9; i++) {
                out[2 * i] = r.left + (i % 3 + 0.5f) * cw;
                out[2 * i + 1] = r.top + (i / 3 + 0.5f) * ch;
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- finding the pad

    private static final String SYSTEMUI = "com.android.systemui";

    /** What the lock screen is showing right now. Plain rects — no nodes kept. */
    private static final class Bouncer {
        boolean seen;                                // visible bouncer views in SystemUI
        Rect pattern;                                // LockPatternView, on screen
        final List<Rect> cells = new ArrayList<>();  // its 9 virtual cells, if exposed
        final Rect[] keys = new Rect[10];            // PIN keys by digit
        final Rect[] looseKeys = new Rect[10];       // fallback: clickable single digits
        int keyCount;
        Rect enter;
        boolean hasPattern() { return pattern != null && !pattern.isEmpty(); }
        boolean hasPin() { return keyCount == 10; }
    }

    private Bouncer scan() {
        Bouncer b = new Bouncer();
        List<AccessibilityWindowInfo> wins = null;
        try { wins = getWindows(); } catch (RuntimeException ignored) {}
        if (wins != null) {
            for (AccessibilityWindowInfo w : wins) {
                AccessibilityNodeInfo root = null;
                try { root = w.getRoot(); } catch (RuntimeException ignored) {}
                if (root != null) walk(root, b);
                w.recycle();
            }
        }
        if (!b.hasPattern() && countKeys(b.keys) == 0) {
            AccessibilityNodeInfo root = null;
            try { root = getRootInActiveWindow(); } catch (RuntimeException ignored) {}
            if (root != null) walk(root, b);
        }
        b.keyCount = countKeys(b.keys);
        if (b.keyCount == 0 && b.seen) {
            System.arraycopy(b.looseKeys, 0, b.keys, 0, 10);
            b.keyCount = countKeys(b.keys);
        }
        return b;
    }

    private static int countKeys(Rect[] keys) {
        int n = 0;
        for (Rect r : keys) if (r != null) n++;
        return n;
    }

    /** Depth-first over one window, SystemUI only. Recycles every node it touches. */
    private void walk(AccessibilityNodeInfo root, Bouncer b) {
        CharSequence pkg = root.getPackageName();
        if (pkg == null || !SYSTEMUI.contentEquals(pkg)) { root.recycle(); return; }
        ArrayDeque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int budget = 4000;
        while (!stack.isEmpty()) {
            AccessibilityNodeInfo n = stack.pop();
            if (--budget < 0) { n.recycle(); continue; }   // drain and recycle the rest
            boolean visible = n.isVisibleToUser();
            String id = n.getViewIdResourceName();
            CharSequence cls = n.getClassName();

            boolean isPattern = (cls != null && cls.toString().endsWith("LockPatternView"))
                             || (id != null && id.endsWith(":id/lockPatternView"));
            if (isPattern) {
                if (visible) {
                    Rect r = new Rect();
                    n.getBoundsInScreen(r);
                    if (!r.isEmpty()) {
                        b.pattern = r;
                        b.seen = true;
                        b.cells.clear();
                        collectCells(n, b.cells);
                    }
                }
                n.recycle();          // its children are the virtual cells; done
                continue;
            }

            if (visible) {
                if (id != null) {
                    if (id.contains("bouncer") || id.contains("keyguard_pattern")
                            || id.contains("keyguard_pin") || id.contains("keyguard_password")
                            || id.contains("keyguard_sim")) {
                        b.seen = true;
                    }
                    int digit = keyDigit(id);
                    if (digit >= 0) {
                        Rect r = new Rect();
                        n.getBoundsInScreen(r);
                        if (!r.isEmpty()) { b.keys[digit] = r; b.seen = true; }
                    } else if (id.endsWith(":id/key_enter")) {
                        Rect r = new Rect();
                        n.getBoundsInScreen(r);
                        if (!r.isEmpty()) b.enter = r;
                    }
                }
                if (n.isClickable()) {
                    int d = singleDigit(n.getText());
                    if (d < 0) d = singleDigit(n.getContentDescription());
                    if (d >= 0 && b.looseKeys[d] == null) {
                        Rect r = new Rect();
                        n.getBoundsInScreen(r);
                        if (!r.isEmpty()) b.looseKeys[d] = r;
                    }
                }
            }

            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo c = null;
                try { c = n.getChild(i); } catch (RuntimeException ignored) {}
                if (c != null) stack.push(c);
            }
            n.recycle();
        }
    }

    /** LockPatternView exposes its cells as 9 virtual children; use them only
     *  if all 9 are there with real bounds. */
    private static void collectCells(AccessibilityNodeInfo pattern, List<Rect> out) {
        int count = pattern.getChildCount();
        if (count != 9) return;
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo c = null;
            try { c = pattern.getChild(i); } catch (RuntimeException ignored) {}
            if (c == null) continue;
            Rect r = new Rect();
            c.getBoundsInScreen(r);
            c.recycle();
            if (!r.isEmpty()) out.add(r);
        }
        if (out.size() != 9) out.clear();
    }

    /** ":id/key0" … ":id/key9" → 0…9, else -1. */
    private static int keyDigit(String id) {
        int at = id.lastIndexOf(":id/key");
        if (at < 0 || id.length() != at + 8) return -1;
        char c = id.charAt(at + 7);
        return c >= '0' && c <= '9' ? c - '0' : -1;
    }

    private static int singleDigit(CharSequence s) {
        if (s == null || s.length() != 1) return -1;
        char c = s.charAt(0);
        return c >= '0' && c <= '9' ? c - '0' : -1;
    }

    /** Deep-link the user to the Accessibility settings page. */
    public static void openSettings(Context ctx) {
        Intent i = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }
}
