package dev.inquiry.logistics;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class LogisticsActivity extends Activity {
    private static final int INK = Color.rgb(20, 45, 38);
    private static final int DETAIL = Color.rgb(64, 86, 78);

    private static final String SIGNED_IN = "signed_in";
    private static final String DEMO_CODE = "418206";

    private Screen screen = Screen.HOME;
    private Order lookupOrder;
    private String ordersFilter = "";
    // A lookup opened from the list goes back to it; one opened by a link leaves the app.
    private boolean openedFromList;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null) {
            displayIntent(getIntent());
        } else {
            String orderId = savedInstanceState.getString("lookup_order");
            if (orderId != null) {
                lookupOrder = Order.valueOf(orderId);
            }
            ordersFilter = savedInstanceState.getString("orders_filter", "");
            openedFromList = savedInstanceState.getBoolean("opened_from_list");
            show(Screen.valueOf(savedInstanceState.getString("screen")));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Android delivers a tap on the icon here when another app opened this one. The User is
        // switching back to the screen they left, not starting over.
        if (intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            return;
        }
        setIntent(intent);
        displayIntent(intent);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("screen", screen.name());
        state.putString("orders_filter", ordersFilter);
        state.putBoolean("opened_from_list", openedFromList);
        if (lookupOrder != null) {
            state.putString("lookup_order", lookupOrder.name());
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        switch (screen) {
            case VERIFY -> show(Screen.LOGIN);
            case LOGIN, CONTINUE, ORDERS, STATUS_IMAGE -> show(Screen.HOME);
            case LOOKUP -> {
                if (openedFromList) {
                    openedFromList = false;
                    show(Screen.ORDERS);
                } else {
                    super.onBackPressed();
                }
            }
            case HOME -> super.onBackPressed();
        }
    }

    private void displayIntent(Intent intent) {
        boolean isLookup = intent != null && Intent.ACTION_VIEW.equals(intent.getAction());
        lookupOrder = isLookup ? resolveOrder(intent.getData()) : null;
        openedFromList = false;
        show(isLookup ? Screen.LOOKUP : Screen.HOME);
    }

    private void show(Screen next) {
        screen = next;
        if (next == Screen.LOGIN || next == Screen.VERIFY) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        switch (next) {
            case HOME -> showHome();
            case LOOKUP -> showLookup(lookupOrder);
            case LOGIN -> showLogin();
            case VERIFY -> showVerification();
            case CONTINUE -> showContinue();
            case ORDERS -> showOrders(ordersFilter);
            case STATUS_IMAGE -> showImageStatus();
        }
    }

    private void showHome() {
        LinearLayout content = page("Inquiry Logistics", R.id.fixture_home);
        addButton(content, "Browse orders", () -> {
            boolean signedIn = getPreferences(MODE_PRIVATE).getBoolean(SIGNED_IN, false);
            ordersFilter = "";
            show(signedIn ? Screen.ORDERS : Screen.LOGIN);
        }).setId(R.id.fixture_browse);
        addButton(content, "Delivery status image", () -> show(Screen.STATUS_IMAGE))
                .setId(R.id.fixture_status_image_button);
        addButton(content, "Reset demo", () -> {
            getPreferences(MODE_PRIVATE).edit().remove(SIGNED_IN).apply();
            Toast.makeText(this, "Demo reset", Toast.LENGTH_SHORT).show();
        }).setId(R.id.fixture_reset);
    }

    private void showImageStatus() {
        LinearLayout content = page("Delivery status", R.id.fixture_image_only);
        addText(content, "Order B24", 20, INK);
        ImageView status = new ImageView(this);
        status.setImageResource(R.drawable.delivery_status_b24);
        status.setAdjustViewBounds(true);
        status.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content.addView(status, ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void showLogin() {
        LinearLayout content = page("Sign in", R.id.fixture_sign_in);
        addText(content, "Demo account", 16, DETAIL);
        addText(content, "courier@example.test", 20, INK);
        addButton(content, "Sign in", () -> show(Screen.VERIFY));
    }

    private void showVerification() {
        LinearLayout content = page("Verify your sign-in", R.id.fixture_verification_code);
        addText(content, "Use demo code " + DEMO_CODE + ".", 16, DETAIL);
        EditText code = new EditText(this);
        code.setSingleLine();
        code.setHint("Verification code");
        code.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        content.addView(code);
        addButton(content, "Verify code", () -> {
            if (!DEMO_CODE.contentEquals(code.getText())) {
                code.setError("Enter the demo verification code.");
                return;
            }
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(
                    code.getWindowToken(), 0);
            show(Screen.CONTINUE);
        });
    }

    private void showContinue() {
        LinearLayout content = page("Verification complete", R.id.fixture_manual_continue);
        addButton(content, "Continue to orders", () -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean(SIGNED_IN, true).apply();
            show(Screen.ORDERS);
        });
    }

    private void showOrders(String filter) {
        ordersFilter = filter;
        LinearLayout content = page("Orders", R.id.fixture_orders);
        EditText search = new EditText(this);
        search.setSingleLine();
        search.setId(R.id.fixture_search);
        search.setHint("Search orders");
        content.addView(search);
        addButton(content, "Search", () -> showOrders(search.getText().toString()))
                .setId(R.id.fixture_search_button);
        String query = filter.trim().toLowerCase(java.util.Locale.ROOT);
        for (Order order : Order.values()) {
            if (!query.isEmpty()
                    && !order.name().toLowerCase(java.util.Locale.ROOT).contains(query)
                    && !order.status.toLowerCase(java.util.Locale.ROOT).contains(query)) {
                continue;
            }
            TextView orderId = addText(content, "Order " + order.name(), 20, INK);
            orderId.setId(order.labelId);
            orderId.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            TextView status = addText(content, order.status, 16, DETAIL);
            status.setId(order.statusId);
            View.OnClickListener open = view -> {
                lookupOrder = order;
                openedFromList = true;
                show(Screen.LOOKUP);
            };
            orderId.setOnClickListener(open);
            status.setOnClickListener(open);
            orderId.setOnLongClickListener(view -> {
                open.onClick(view);
                return true;
            });
            status.setOnLongClickListener(view -> {
                open.onClick(view);
                return true;
            });
        }
    }

    private static Order resolveOrder(Uri uri) {
        if (uri == null
                || !"inquiry-logistics".equals(uri.getScheme())
                || !"orders".equals(uri.getEncodedAuthority())
                || uri.getEncodedQuery() != null
                || uri.getEncodedFragment() != null) {
            return null;
        }
        for (Order order : Order.values()) {
            if (("/" + order.name()).equals(uri.getEncodedPath())) {
                return order;
            }
        }
        return null;
    }

    private void showLookup(Order order) {
        if (order == null) {
            LinearLayout content = page("Order not found", R.id.fixture_lookup_missing);
            addText(content, "Check the order number and try again.", 16, DETAIL)
                    .setId(R.id.fixture_try_again);
            return;
        }
        LinearLayout content = page("Order " + order.name(), order.pageId);
        addText(content, order.status, 20, DETAIL).setId(order.statusId);
    }

    private LinearLayout page(String title, int fixturePageId) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setId(fixturePageId);
        content.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        content.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                boolean protectedWindow = (getWindow().getAttributes().flags
                        & WindowManager.LayoutParams.FLAG_SECURE) != 0;
                info.getExtras().putBoolean("io.github.inquirydev.ui.PROTECTED_WINDOW", protectedWindow);
                info.getExtras().putBoolean("io.github.inquirydev.ui.UNREADABLE_SCREEN",
                        fixturePageId == R.id.fixture_image_only);
            }
        });
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(24), dp(24), dp(24));
        scroll.addView(content);
        setContentView(scroll);
        TextView heading = addText(content, title, 28, INK);
        heading.setId(R.id.fixture_heading);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 28) {
            heading.setAccessibilityHeading(true);
        }
        return content;
    }

    private TextView addText(LinearLayout content, String text, int size, int color) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(12);
        content.addView(label, params);
        return label;
    }

    private Button addButton(LinearLayout content, String label, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(8);
        content.addView(button, params);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private enum Screen {
        HOME, LOOKUP, LOGIN, VERIFY, CONTINUE, ORDERS, STATUS_IMAGE
    }

    private enum Order {
        A17("Delivered", R.id.fixture_order_a17, R.id.fixture_lookup_a17, R.id.fixture_delivered_a17),
        B24("Not delivered", R.id.fixture_order_b24, R.id.fixture_lookup_b24, R.id.fixture_not_delivered_b24),
        C31("Delivered", R.id.fixture_order_c31, R.id.fixture_lookup_c31, R.id.fixture_delivered_c31),
        D42("Not delivered", R.id.fixture_order_d42, R.id.fixture_lookup_d42, R.id.fixture_not_delivered_d42);

        final String status;
        final int labelId;
        final int pageId;
        final int statusId;

        Order(String status, int labelId, int pageId, int statusId) {
            this.status = status;
            this.labelId = labelId;
            this.pageId = pageId;
            this.statusId = statusId;
        }
    }
}
