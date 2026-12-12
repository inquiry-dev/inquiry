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
            show(Screen.valueOf(savedInstanceState.getString("screen")));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        displayIntent(intent);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("screen", screen.name());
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
            case HOME, LOOKUP -> super.onBackPressed();
        }
    }

    private void displayIntent(Intent intent) {
        boolean isLookup = intent != null && Intent.ACTION_VIEW.equals(intent.getAction());
        lookupOrder = isLookup ? resolveOrder(intent.getData()) : null;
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
            case ORDERS -> showOrders();
            case STATUS_IMAGE -> showImageStatus();
        }
    }

    private void showHome() {
        LinearLayout content = page("Inquiry Logistics");
        addButton(content, "Browse orders", () -> {
            boolean signedIn = getPreferences(MODE_PRIVATE).getBoolean(SIGNED_IN, false);
            show(signedIn ? Screen.ORDERS : Screen.LOGIN);
        });
        addButton(content, "Delivery status image", () -> show(Screen.STATUS_IMAGE));
        addButton(content, "Reset demo", () -> {
            getPreferences(MODE_PRIVATE).edit().remove(SIGNED_IN).apply();
            Toast.makeText(this, "Demo reset", Toast.LENGTH_SHORT).show();
        });
    }

    private void showImageStatus() {
        LinearLayout content = page("Delivery status");
        addText(content, "Order B24", 20, INK);
        ImageView status = new ImageView(this);
        status.setImageResource(R.drawable.delivery_status_b24);
        status.setAdjustViewBounds(true);
        status.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content.addView(status, ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void showLogin() {
        LinearLayout content = page("Sign in");
        addText(content, "Demo account", 16, DETAIL);
        addText(content, "courier@example.test", 20, INK);
        addButton(content, "Sign in", () -> show(Screen.VERIFY));
    }

    private void showVerification() {
        LinearLayout content = page("Verify your sign-in");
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
        LinearLayout content = page("Verification complete");
        addButton(content, "Continue to orders", () -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean(SIGNED_IN, true).apply();
            show(Screen.ORDERS);
        });
    }

    private void showOrders() {
        LinearLayout content = page("Orders");
        for (Order order : Order.values()) {
            TextView orderId = addText(content, "Order " + order.name(), 20, INK);
            orderId.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            addText(content, order.status, 16, DETAIL);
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
            LinearLayout content = page("Order not found");
            addText(content, "Check the order number and try again.", 16, DETAIL);
            return;
        }
        LinearLayout content = page("Order " + order.name());
        addText(content, order.status, 20, DETAIL);
    }

    private LinearLayout page(String title) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(24), dp(24), dp(24));
        scroll.addView(content);
        setContentView(scroll);
        TextView heading = addText(content, title, 28, INK);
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

    private void addButton(LinearLayout content, String label, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(8);
        content.addView(button, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private enum Screen {
        HOME, LOOKUP, LOGIN, VERIFY, CONTINUE, ORDERS, STATUS_IMAGE
    }

    private enum Order {
        A17("Delivered"),
        B24("Not delivered"),
        C31("Delivered"),
        D42("Not delivered");

        final String status;

        Order(String status) {
            this.status = status;
        }
    }
}
