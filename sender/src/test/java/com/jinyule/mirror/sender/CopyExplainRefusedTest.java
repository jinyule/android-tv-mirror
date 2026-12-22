package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import org.junit.Test;

/** 「连接被拒」说明（IMPL-SPEC §6 {@code p_explain_refused}）：电视进过屏保后接收端可能被系统关掉，不会自动启动（§11.3）。 */
public class CopyExplainRefusedTest {
    @Test public void mentionsScreensaver() {
        assertEquals("电视主页出现后（约 1 分钟），接收端会自动启动，手机这边会自动连上。"
                + "等了很久还不行，或者电视进过屏保（接收端可能被系统关掉了），就在电视上打开一次「镜投接收端」。",
                Copy.P_EXPLAIN_REFUSED_B);
    }
}
