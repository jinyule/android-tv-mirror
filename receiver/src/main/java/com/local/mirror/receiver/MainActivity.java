package com.local.mirror.receiver;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** 占位：由电视端 worker 实现。 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("镜投（电视端）骨架");
        setContentView(tv);
    }
}
