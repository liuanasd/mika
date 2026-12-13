package org.mikaqacheck.v36landscape;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** No entry point except the icon's real touch handler. */
public final class IconResultActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        final TextView title = new TextView(this);
        title.setGravity(Gravity.CENTER);
        title.setText("Tool Details");
        title.setTextSize(30);
        setContentView(title);
        LoadingActivity.mark("ICON_RESULT");
    }
}
