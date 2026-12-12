package dev.inquiry.logistics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class LogisticsActivityTest {
    @Test
    public void externalLinkResolvesAndShowsTheRequestedOrder() {
        try (ActivityController<LogisticsActivity> controller = openExternal("A17")) {
            assertTrue(visibleText(controller.get()).contains("Order A17"));
        }
        try (ActivityController<LogisticsActivity> controller = openExternal("B24")) {
            assertTrue(visibleText(controller.get()).contains("Order B24"));
        }
    }

    private static ActivityController<LogisticsActivity> openExternal(String order) {
        var context = RuntimeEnvironment.getApplication();
        Intent link = new Intent(Intent.ACTION_VIEW, Uri.parse("inquiry-logistics://orders/" + order))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(context.getPackageName());
        var handlers = context.getPackageManager().queryIntentActivities(
                link, PackageManager.MATCH_DEFAULT_ONLY);
        assertEquals(1, handlers.size());
        var handler = handlers.get(0).activityInfo;
        assertTrue(handler.exported);
        assertEquals(LogisticsActivity.class.getName(), handler.name);
        return Robolectric.buildActivity(LogisticsActivity.class,
                link.setComponent(new ComponentName(handler.packageName, handler.name))).setup();
    }

    private static List<String> visibleText(LogisticsActivity activity) {
        List<String> labels = new ArrayList<>();
        collectText(activity.findViewById(android.R.id.content), labels);
        return labels;
    }

    private static void collectText(View view, List<String> labels) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (view instanceof TextView text) {
            labels.add(text.getText().toString());
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collectText(group.getChildAt(i), labels);
            }
        }
    }
}
