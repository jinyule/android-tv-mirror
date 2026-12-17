package com.local.mirror.sender;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** 占位：由手机端 worker 实现。 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("镜投（手机端）骨架");
        setContentView(tv);
    }
}
