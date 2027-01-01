package dev.inquiry.logistics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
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
            assertNotNull(controller.get().findViewById(R.id.fixture_lookup_a17));
            assertNotNull(controller.get().findViewById(R.id.fixture_delivered_a17));
        }
        try (ActivityController<LogisticsActivity> controller = openExternal("B24")) {
            assertTrue(visibleText(controller.get()).contains("Order B24"));
            assertNotNull(controller.get().findViewById(R.id.fixture_lookup_b24));
            assertNotNull(controller.get().findViewById(R.id.fixture_not_delivered_b24));
        }
    }

    @Test
    public void unknownAndMalformedLinksStayUnavailable() {
        try (ActivityController<LogisticsActivity> controller = openExternal("M99")) {
            assertTrue(visibleText(controller.get()).contains("Order not found"));
            controller.newIntent(linkFor("A17/extra"));
            assertTrue(visibleText(controller.get()).contains("Order not found"));
            assertFalse(visibleText(controller.get()).contains("Order A17"));
        }
    }

    @Test
    public void newExternalIntentRefreshesAnAlreadyOpenLookup() {
        try (ActivityController<LogisticsActivity> controller = openExternal("A17")) {
            controller.newIntent(linkFor("B24"));
            assertEquals(List.of("Order B24", "Not delivered"), visibleText(controller.get()));
            controller.recreate();
            assertEquals(List.of("Order B24", "Not delivered"), visibleText(controller.get()));
        }
    }

    @Test
    public void tappingTheIconKeepsTheScreenAnAppOpenedTheFixtureOn() {
        // An app that opens the fixture does not add the launcher's action and category.
        try (ActivityController<LogisticsActivity> controller =
                Robolectric.buildActivity(LogisticsActivity.class, new Intent()).setup()) {
            tap(controller.get(), "Browse orders");
            controller.newIntent(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER));
            assertTrue(visibleText(controller.get()).contains("Demo account"));
            controller.newIntent(new Intent());
            assertTrue("An app that opens the fixture gets its home screen",
                visibleText(controller.get()).contains("Browse orders"));
        }
    }

    @Test
    public void simulatedSignInReturnsControlBeforeShowingMixedOrders() {
        try (ActivityController<LogisticsActivity> controller = launch()) {
            LogisticsActivity activity = controller.get();
            tap(activity, "Browse orders");
            assertTrue("The login screen is visible", visibleText(activity).contains("Demo account"));
            assertTrue(isProtected(activity));
            assertNotNull(activity.findViewById(R.id.fixture_sign_in));
            tap(activity, "Sign in");
            assertTrue(visibleText(activity).contains("Verify your sign-in"));
            assertTrue(isProtected(activity));
            assertNotNull(activity.findViewById(R.id.fixture_verification_code));
            assertTrue(activity.findViewById(R.id.fixture_verification_code).createAccessibilityNodeInfo()
                    .getExtras().getBoolean("io.github.inquirydev.ui.PROTECTED_WINDOW"));
            EditText code = find(activity, EditText.class, input ->
                    "Verification code".contentEquals(input.getHint()));
            assertNotNull(code);
            code.setText("000000");
            tap(activity, "Verify code");
            assertNotNull(code.getError());
            code.setText("418206");
            tap(activity, "Verify code");
            assertTrue(visibleText(activity).contains("Verification complete"));
            assertFalse(visibleText(activity).contains("Order A17"));
            assertFalse(isProtected(activity));
            assertNotNull(activity.findViewById(R.id.fixture_manual_continue));
            tap(activity, "Continue to orders");
            assertEquals(orderRows(), visibleText(activity));
            assertNotNull(activity.findViewById(R.id.fixture_orders));
        }
    }

    @Test
    public void resetSignsOutAndRestoresTheSameOrdersAndExternalLookup() {
        List<String> firstList;
        List<String> firstLookup;
        try (ActivityController<LogisticsActivity> controller = openExternal("A17")) {
            firstLookup = visibleText(controller.get());
        }
        try (ActivityController<LogisticsActivity> controller = launch()) {
            LogisticsActivity activity = controller.get();
            signIn(activity);
            firstList = visibleText(activity);
            activity.onBackPressed();
            tap(activity, "Browse orders");
            assertEquals(firstList, visibleText(activity));
            activity.onBackPressed();
            tap(activity, "Reset demo");
        }
        try (ActivityController<LogisticsActivity> controller = launch()) {
            LogisticsActivity activity = controller.get();
            tap(activity, "Browse orders");
            assertTrue("Reset requires a fresh sign-in", visibleText(activity).contains("Demo account"));
            finishSignIn(activity);
            assertEquals(orderRows(), firstList);
            assertEquals(firstList, visibleText(activity));
            tapResetFromOrders(activity);
        }
        try (ActivityController<LogisticsActivity> controller = openExternal("A17")) {
            assertEquals(List.of("Order A17", "Delivered"), firstLookup);
            assertEquals(firstLookup, visibleText(controller.get()));
        }
    }

    private static void tapResetFromOrders(LogisticsActivity activity) {
        activity.onBackPressed();
        tap(activity, "Reset demo");
    }

    private static void signIn(LogisticsActivity activity) {
        tap(activity, "Browse orders");
        finishSignIn(activity);
    }

    private static void finishSignIn(LogisticsActivity activity) {
        tap(activity, "Sign in");
        EditText code = find(activity, EditText.class, input ->
                "Verification code".contentEquals(input.getHint()));
        assertNotNull(code);
        code.setText("418206");
        tap(activity, "Verify code");
        tap(activity, "Continue to orders");
    }

    @Test
    public void deliveryStatusIsShownAsAnImageWithoutExposingItInTheScreenTree() {
        try (ActivityController<LogisticsActivity> controller = launch()) {
            LogisticsActivity activity = controller.get();
            tap(activity, "Delivery status image");
            assertEquals("The screen tree omits the delivery status",
                    List.of("Delivery status", "Order B24"), visibleText(activity));
            assertNotNull(activity.findViewById(R.id.fixture_image_only));
            assertTrue(activity.findViewById(R.id.fixture_image_only).createAccessibilityNodeInfo()
                    .getExtras().getBoolean("io.github.inquirydev.ui.UNREADABLE_SCREEN"));
            ImageView image = find(activity, ImageView.class, candidate ->
                    candidate.getDrawable() instanceof BitmapDrawable);
            assertNotNull(image);
            assertTrue(image.getDrawable().getIntrinsicWidth() > 0);
            assertTrue(image.getDrawable().getIntrinsicHeight() > 0);
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, image.getImportantForAccessibility());
            assertNull(image.getContentDescription());
            assertFalse(isProtected(activity));
        }
    }

    @Test
    public void ordersCanBeSearchedAndOpenedFromTheList() {
        try (ActivityController<LogisticsActivity> controller = launch()) {
            LogisticsActivity activity = controller.get();
            signIn(activity);
            EditText search = activity.findViewById(R.id.fixture_search);
            org.junit.Assert.assertNotNull(search);
            assertEquals("Search orders", search.getHint().toString());
            search.setText("B24");
            tap(activity, "Search");
            assertEquals(List.of("Orders", "", "Search", "Order B24", "Not delivered"), visibleText(activity));
            TextView row = null;
            for (Object candidate : new Object[]{activity.findViewById(R.id.fixture_order_b24), activity.findViewById(R.id.fixture_not_delivered_b24)}) {
                if (candidate instanceof TextView text) row = text;
            }
            org.junit.Assert.assertNotNull(row);
            assertTrue(row.performClick());
            assertTrue(visibleText(activity).contains("Order B24"));
            assertTrue(visibleText(activity).contains("Not delivered"));
        }
    }

    @Test
    public void backFromAnOrderOpenedInTheListReturnsToTheSameSearchResults() {
        try (ActivityController<LogisticsActivity> controller = launch()) {
            LogisticsActivity activity = controller.get();
            signIn(activity);
            EditText search = activity.findViewById(R.id.fixture_search);
            search.setText("Not delivered");
            tap(activity, "Search");
            List<String> results = visibleText(activity);
            assertTrue(activity.findViewById(R.id.fixture_order_b24).performClick());
            assertEquals(List.of("Order B24", "Not delivered"), visibleText(activity));

            activity.onBackPressed();

            assertEquals(results, visibleText(activity));
            assertFalse(activity.isFinishing());
            activity.onBackPressed();
            tap(activity, "Browse orders");
            assertEquals("Browse orders starts unfiltered", orderRows(), visibleText(activity));
        }
    }

    private static List<String> orderRows() {
        return List.of("Orders", "", "Search", "Order A17", "Delivered", "Order B24", "Not delivered",
                "Order C31", "Delivered", "Order D42", "Not delivered");
    }

    private static boolean isProtected(LogisticsActivity activity) {
        return (activity.getWindow().getAttributes().flags
                & WindowManager.LayoutParams.FLAG_SECURE) != 0;
    }

    private static ActivityController<LogisticsActivity> launch() {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        return Robolectric.buildActivity(LogisticsActivity.class, intent).setup();
    }

    private static void tap(LogisticsActivity activity, String label) {
        Button button = find(activity, Button.class, candidate ->
                label.contentEquals(candidate.getText()));
        assertNotNull("Expected visible button " + label, button);
        assertTrue(button.performClick());
    }

    private static <T extends View> T find(
            LogisticsActivity activity, Class<T> type, Predicate<T> matches) {
        return find(activity.findViewById(android.R.id.content), type, matches);
    }

    private static <T extends View> T find(View view, Class<T> type, Predicate<T> matches) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (type.isInstance(view) && matches.test(type.cast(view))) {
            return type.cast(view);
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                T match = find(group.getChildAt(i), type, matches);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }

    private static ActivityController<LogisticsActivity> openExternal(String order) {
        var context = RuntimeEnvironment.getApplication();
        Intent link = linkFor(order);
        var handlers = context.getPackageManager().queryIntentActivities(
                link, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY));
        assertEquals(1, handlers.size());
        var handler = handlers.get(0).activityInfo;
        assertTrue(handler.exported);
        assertEquals(LogisticsActivity.class.getName(), handler.name);
        return Robolectric.buildActivity(LogisticsActivity.class,
                link.setComponent(new ComponentName(handler.packageName, handler.name))).setup();
    }

    private static Intent linkFor(String order) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse("inquiry-logistics://orders/" + order))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(RuntimeEnvironment.getApplication().getPackageName());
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
