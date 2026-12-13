package io.github.inquirydev.host;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import java.util.TreeSet;

/** Displays the received Intent in the test APK without acting on it. */
public class HandoffReceiver extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent received = getIntent();
        StringBuilder preview = new StringBuilder();
        append(preview, received.getAction());
        append(preview, received.getType());
        append(preview, received.getDataString());
        Bundle extras = received.getExtras();
        if (extras != null) {
            for (String key : new TreeSet<>(extras.keySet())) {
                String value = received.getStringExtra(key);
                if (value != null) append(preview, key + ": " + value);
            }
        }
        TextView text = new TextView(this);
        text.setText(preview);
        setContentView(text);
    }

    private static void append(StringBuilder preview, String value) {
        if (value != null) preview.append(value).append('\n');
    }
}
