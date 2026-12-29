package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.CheckBox;
import android.widget.Switch;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class PhoneUiControlsTest {
    @Test public void checkStateIsReadOnEveryQueryAndEnabledCanBeOverridden() {
        View row = new View(RuntimeEnvironment.getApplication());
        row.setEnabled(false);
        PhoneUi.checkable(row, CheckBox.class, row::isSelected, null);
        AccessibilityNodeInfo before = row.createAccessibilityNodeInfo();
        assertEquals("android.widget.CheckBox", before.getClassName());
        assertTrue(before.isCheckable());
        assertFalse(before.isChecked());
        assertFalse(before.isEnabled());
        row.setSelected(true);
        assertTrue(row.createAccessibilityNodeInfo().isChecked());

        row.setEnabled(true);
        PhoneUi.checkable(row, Switch.class, row::isSelected, false);
        AccessibilityNodeInfo busy = row.createAccessibilityNodeInfo();
        assertEquals("android.widget.Switch", busy.getClassName());
        assertTrue(busy.isChecked());
        assertFalse(busy.isEnabled());
    }

    @Test public void buttonsKeepLabelColorTouchHeightAndClickInBothThemes() {
        for (PhoneColors c : new PhoneColors[]{PhoneColors.DAY, PhoneColors.NIGHT}) {
            PhoneUi ui = new PhoneUi(RuntimeEnvironment.getApplication(), c);
            for (boolean primary : new boolean[]{false, true}) {
                TextView button = ui.nbtn("test", primary, view -> view.setSelected(true));
                assertEquals(primary ? c.ink : c.amberText, button.getCurrentTextColor());
                assertEquals(ui.dp(44), button.getMinHeight());
                assertTrue(button.isFocusable());
                assertTrue(button.performClick());
                assertTrue(button.isSelected());
            }
        }
    }
}
