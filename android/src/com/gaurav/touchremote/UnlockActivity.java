package com.gaurav.touchremote;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

/**
 * An invisible window whose only job is to make the phone show its secure
 * bouncer (the pattern / PIN pad), so TouchService can draw on it.
 *
 * requestDismissKeyguard() must come from an Activity that is showing over the
 * lock screen — hence showWhenLocked + turnScreenOn. It never sees the
 * credential: the drawing is done by the accessibility service. It lives in its
 * own empty task affinity so starting it never brings MainActivity forward.
 */
public class UnlockActivity extends Activity {

    /** Give up after this long — the bouncer stays up on its own if needed. */
    private static final long TIMEOUT_MS = 15_000;

    private static UnlockActivity live;   // main thread only

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout = this::finish;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        live = this;
        // Invisible AND untouchable: the pattern must reach the bouncer, never us.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                               | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        askForBouncer();
    }

    /** singleTop: a retry after a wrong pattern lands here instead of stacking. */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        askForBouncer();
    }

    private void askForBouncer() {
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, TIMEOUT_MS);
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isKeyguardLocked()) { finish(); return; }
        km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
            @Override public void onDismissError()     { finish(); }
            @Override public void onDismissSucceeded() { finish(); }
            @Override public void onDismissCancelled() { finish(); }
        });
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(timeout);
        if (live == this) live = null;
        super.onDestroy();
    }

    /**
     * Close it if it's up — before a swipe that must reach the lock screen.
     * Returns true if it was still around (even if already finishing): finish()
     * completes asynchronously, and until it has, it keeps the keyguard occluded.
     */
    static boolean dismiss() {
        UnlockActivity a = live;
        if (a == null) return false;
        if (!a.isFinishing()) a.finish();
        return true;
    }

    /** Called by TouchService. The service is exempt from background-start limits. */
    static void show(Context ctx) {
        Intent i = new Intent(ctx, UnlockActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                 | Intent.FLAG_ACTIVITY_SINGLE_TOP
                 | Intent.FLAG_ACTIVITY_NO_ANIMATION
                 | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        ctx.startActivity(i);
    }
}
