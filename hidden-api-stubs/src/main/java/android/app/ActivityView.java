package android.app;

import android.content.Context;
import android.content.Intent;
import android.view.ViewGroup;

/**
 * Stub of the hidden framework class (Android 9-11) that shows another app's activity inside a
 * view, on a virtual display. Signatures as in android-9.0.0_r1; the bodies are never used.
 */
public class ActivityView extends ViewGroup {
    public ActivityView(Context context) {
        super(context);
        throw new RuntimeException("Stub!");
    }

    public void setCallback(StateCallback callback) {
        throw new RuntimeException("Stub!");
    }

    public void startActivity(Intent intent) {
        throw new RuntimeException("Stub!");
    }

    public void release() {
        throw new RuntimeException("Stub!");
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        throw new RuntimeException("Stub!");
    }

    public abstract static class StateCallback {
        public abstract void onActivityViewReady(ActivityView view);

        public abstract void onActivityViewDestroyed(ActivityView view);
    }
}
