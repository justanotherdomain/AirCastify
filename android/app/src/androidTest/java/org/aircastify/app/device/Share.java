package org.aircastify.app.device;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;

/** What a file manager does when the owner opens one video, or shares several, with AirCastify. */
public class Share extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        ArrayList<Uri> files = new ArrayList<>();
        for (String name : getIntent().getStringExtra("names").split(",")) files.add(Uri.parse("content://org.aircastify.app.test.files/" + name));
        Intent intent = files.size() == 1
            ? new Intent(Intent.ACTION_VIEW).setDataAndType(files.get(0), getContentResolver().getType(files.get(0)))
            : new Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, files);
        startActivity(intent.setPackage("org.aircastify.app").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        finish();
    }
}
