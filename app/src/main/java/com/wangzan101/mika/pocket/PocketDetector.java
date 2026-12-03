package com.wangzan101.mika.pocket;

/** Debounces covered and dark readings, with manual-dismiss suppression and auto-dismiss on uncover. */
public final class PocketDetector {
    public static final long COVER_DEBOUNCE_MS = 2000L;
    public static final long AUTO_DISMISS_MS = 600L;

    private long since = -1;
    private long uncoverSince = -1;
    private boolean fired, suppressed;

    public boolean update(boolean candidate, boolean ready, boolean away, long now) {
        if (!ready) { since = -1; return false; }
        if (suppressed) {
            if (away) { since = -1; fired = false; suppressed = false; uncoverSince = -1; }
            return false;
        }
        if (!candidate) { since = -1; fired = false; return false; }
        uncoverSince = -1;
        if (fired) return false;
        if (since < 0) { since = now; return false; }
        if (now - since < COVER_DEBOUNCE_MS) return false;
        fired = true;
        return true;
    }

    /** 离开遮挡且连续 [AUTO_DISMISS_MS] 未再遮挡时自动解除防误触，避免掏出手机或移开手后仍被锁住屏幕。 */
    public boolean shouldAutoDismiss(boolean candidate, boolean ready, boolean away, long now) {
        if (!fired || !ready) {
            uncoverSince = -1;
            return false;
        }
        if (candidate || !away) {
            uncoverSince = -1;
            return false;
        }
        if (uncoverSince < 0) {
            uncoverSince = now;
            return false;
        }
        if (now - uncoverSince < AUTO_DISMISS_MS) return false;
        fired = false;
        since = -1;
        uncoverSince = -1;
        return true;
    }

    public void dismiss() { suppressed = true; uncoverSince = -1; }
    public void failed() { fired = false; since = -1; uncoverSince = -1; }
}
