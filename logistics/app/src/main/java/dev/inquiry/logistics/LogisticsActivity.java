package dev.inquiry.logistics;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class LogisticsActivity extends Activity {
    private static final int INK = Color.rgb(20, 45, 38);
    private static final int DETAIL = Color.rgb(64, 86, 78);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        displayIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        displayIntent(intent);
    }

    private void displayIntent(Intent intent) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())) {
            showLookup(resolveOrder(intent.getData()));
        } else {
            page("Inquiry Logistics");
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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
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
