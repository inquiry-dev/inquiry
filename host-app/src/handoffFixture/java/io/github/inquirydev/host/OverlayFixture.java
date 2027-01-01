package io.github.inquirydev.host;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

/** Covers the screen with another app's overlay window, or removes it when "remove" is set. */
public class OverlayFixture extends Activity {
    private static View overlay;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowManager windows = (WindowManager) getApplicationContext().getSystemService(WINDOW_SERVICE);
        if (overlay != null) {
            windows.removeViewImmediate(overlay);
            overlay = null;
        }
        if (!getIntent().getBooleanExtra("remove", false)) {
            overlay = new View(getApplicationContext());
            overlay.setBackgroundColor(Color.MAGENTA);
            windows.addView(overlay, new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.OPAQUE));
        }
        finish();
    }
}
