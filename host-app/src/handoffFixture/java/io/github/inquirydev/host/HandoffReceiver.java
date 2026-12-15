package io.github.inquirydev.host;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.net.Uri;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.TreeSet;

/** Displays the received Intent or the digest of the PDF it can open. */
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
                if (Intent.EXTRA_STREAM.equals(key)) continue;
                String value = received.getStringExtra(key);
                if (value != null) append(preview, key + ": " + value);
            }
        }
        if (Intent.ACTION_SEND.equals(received.getAction()) && "application/pdf".equals(received.getType())) {
            append(preview, readPdf(received));
        }
        TextView text = new TextView(this);
        text.setText(preview);
        setContentView(text);
        if (Intent.ACTION_SEND.equals(received.getAction()) && "application/pdf".equals(received.getType())) {
            text.setOnClickListener(view -> text.setText(readPdf(received)));
        }
    }

    @SuppressWarnings("deprecation")
    private String readPdf(Intent received) {
        Uri uri = received.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri == null) return "PDF unavailable";
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) return "PDF unavailable";
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1; ) {
                digest.update(buffer, 0, count);
            }
            StringBuilder result = new StringBuilder("SHA-256: ");
            for (byte value : digest.digest()) result.append(String.format("%02x", value & 0xff));
            return result.toString();
        } catch (IOException | SecurityException unavailable) {
            return "PDF unavailable";
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void append(StringBuilder preview, String value) {
        if (value != null) preview.append(value).append('\n');
    }
}
