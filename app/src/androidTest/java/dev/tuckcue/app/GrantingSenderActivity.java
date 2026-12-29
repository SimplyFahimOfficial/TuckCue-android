package dev.tuckcue.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Another app sharing a protected file with a temporary grant. It runs in the test APK's process, so
 * the grant is real. Java because that process has no Kotlin runtime.
 */
public class GrantingSenderActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri uri = getIntent().getData();
        Intent share = new Intent(Intent.ACTION_SEND)
                .setType("image/png")
                .setComponent(new ComponentName(
                        getIntent().getStringExtra("package"), "dev.tuckcue.app.capture.ShareActivity"))
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(ClipData.newRawUri(null, uri));
        startActivity(share);
        finish();
    }
}
