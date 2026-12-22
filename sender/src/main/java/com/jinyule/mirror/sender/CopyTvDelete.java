package com.jinyule.mirror.sender;

/**
 * 删除用过的电视（BEHAVIOR-SPEC §61）的文案。和 {@link Copy} 一样只放常量，文案单测和断行单测经
 * {@link CopyClasses#ADDED} 扫到这里。
 */
final class CopyTvDelete {
    private CopyTvDelete() {
    }

    static final String TD_DELETE = "删除";
    /** 读屏：一行里的垃圾桶。 */
    static final String TD_ICON = "删除「%s」";
    static final String TD_ICON_BUSY = "删除「%s」，投屏结束后再删";
    /** 划得够远，松手就删。 */
    static final String TD_RELEASE = "松手就删";
    static final String TD_BUSY = "正在投「%s」，投屏结束后再删";

    // ---- 删完 ----
    static final String TD_DONE = "已删除「%s」";
    static final String TD_DONE_N = "已删除 %d 台电视";
    static final String TD_UNDO = "撤销";
    static final String TD_RESTORED = "已恢复「%s」";
    static final String TD_RESTORED_N = "已恢复 %d 台电视";

    // ---- 多选 ----
    static final String TD_MANAGE = "管理";
    /** 读屏：长按一行会怎样。 */
    static final String TD_LONG_PRESS = "多选";
    static final String TD_PICK_TITLE = "选要删的电视";
    static final String TD_ALL = "全选";
    static final String TD_NONE = "全不选";
    static final String TD_FINISH = "完成";
    static final String TD_DELETE_N = "删除（%d）";
    /** 一台都没勾时，按钮上的字。 */
    static final String TD_PICK_FIRST = "先勾上要删的电视";
    static final String TD_ROW_FOUND = "只是搜到的，没有记录，不用删";
    static final String TD_ROW_BUSY = "正在投，投屏结束后再删";
    /** 读屏：一行有没有勾上（系统自己念不出时用）。 */
    static final String TD_CHECKED = "已勾选";
    static final String TD_UNCHECKED = "未勾选";

    // ---- 批量删之前问一次 ----
    static final String TD_ASK_1 = "删除「%s」？";
    static final String TD_ASK_2 = "删除「%1$s」和「%2$s」？";
    static final String TD_ASK_N = "删除「%1$s」「%2$s」等 %3$d 台电视？";
    static final String TD_ASK_BODY = "起的名字会一起删掉。以后要投，重新搜索或扫码就行，电视上可能要再确认一次。";
    static final String TD_ASK_PINNED = "放在桌面上的图标不会自己消失，不要了在桌面上删。";
    static final String TD_ASK_CANCEL = "先不删";

    /** 电视删掉以后，桌面上单独放的图标改成这个名字（镜投不能替用户删桌面图标）。 */
    static final String TD_ICON_OFF = "已失效 %s";
}
