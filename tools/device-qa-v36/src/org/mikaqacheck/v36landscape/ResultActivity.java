package org.mikaqacheck.v36landscape;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** Non-exported result with independent, readable confirmation. */
public final class ResultActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LoadingActivity.edge(this);
        final TextView title = new TextView(this);
        title.setGravity(Gravity.CENTER);
        title.setText("Help Center");
        title.setTextSize(30);
        setContentView(title);
        LoadingActivity.mark("RESULT");
    }
}
