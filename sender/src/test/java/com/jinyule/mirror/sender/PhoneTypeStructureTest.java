package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import android.app.assist.AssistStructure;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStructure;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.function.BiConsumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** Mate 20 Pro：窗口里任一输入框触发自动填充时，系统也会截取已滚动的普通文字。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 36})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PhoneTypeStructureTest {
    @Test public void assist() throws Exception {
        checkStructure((text, structure) -> {
            text.onProvideStructure(structure);
            text.onProvideVirtualStructure(structure);
        });
    }

    @Test public void autofill() throws Exception {
        checkStructure((text, structure) -> {
            text.onProvideAutofillStructure(structure, 0);
            text.onProvideAutofillVirtualStructure(structure, 0);
        });
    }

    @Config(sdk = {30, 36})
    @Test public void contentCapture() throws Exception {
        checkStructure((text, structure) -> text.onProvideContentCaptureStructure(structure, 0));
    }

    private void checkStructure(BiConsumer<PhoneType.Text, ViewStructure> provide) throws Exception {
        String raw = "电视上打开「镜投接收端」，左下角写着电视地址。\n输入地址";
        PhoneType.Text text = new PhoneType.Text(RuntimeEnvironment.getApplication());
        text.setLayoutParams(new ViewGroup.LayoutParams(-1, -2));
        text.setText(raw);
        text.measure(View.MeasureSpec.makeMeasureSpec(2048, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        text.layout(0, 0, text.getMeasuredWidth(), text.getMeasuredHeight());
        Layout layout = text.getLayout();
        assertEquals(2, layout.getLineCount());
        assertEquals(28, text.getText().length());
        assertEquals(30, layout.getLineEnd(1));
        String shown = layout.getText().toString();
        assertTrue(shown.contains("\u2060"));
        // 只让末行可见。若从 0 开始，Android 10 会直接交出全文，绕过 subSequence(26, 30)。
        // 两个 JOIN 都在首行，Android 16 即使截断越界的结束下标，也会少报末行前两个字。
        assertEquals(26, layout.getLineStart(1));
        text.scrollTo(0, layout.getLineTop(1) + text.getTotalPaddingTop());

        // 用系统实际写入 AssistStructure 的 ViewStructure，构造器在 SDK 中隐藏。
        AssistStructure.ViewNode node = ReflectionHelpers.callConstructor(AssistStructure.ViewNode.class);
        ViewStructure structure = ReflectionHelpers.callConstructor(
                Class.forName("android.app.assist.AssistStructure$ViewNodeBuilder").asSubclass(ViewStructure.class),
                ClassParameter.from(AssistStructure.class, ReflectionHelpers.callConstructor(AssistStructure.class)),
                ClassParameter.from(AssistStructure.ViewNode.class, node),
                ClassParameter.from(boolean.class, false));
        provide.accept(text, structure);
        assertEquals(shown.substring(layout.getLineStart(1)), node.getText().toString());
        assertEquals(raw, text.getText().toString());
        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
        text.onInitializeAccessibilityNodeInfo(info);
        assertEquals(raw, info.getText().toString());
    }

    @Test public void manualAddressOptsOutOfAutofill() {
        PhoneUi ui = new PhoneUi(RuntimeEnvironment.getApplication(), PhoneColors.DAY);
        PhonePanels.Address address = new PhonePanels.Address(ui, "", -1, -1, false, result -> {}, () -> {});
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, address.field.getImportantForAutofill());
    }
}
