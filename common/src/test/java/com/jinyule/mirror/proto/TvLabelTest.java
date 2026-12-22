package com.jinyule.mirror.proto;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TvLabelTest {
    private static final String ID = "7f3a41c8-0000-4000-8000-000000000001";

    @Test public void codeIsTheFirstFourCharsUpperCase() {
        assertEquals("7F3A", TvLabel.code(ID));
    }

    @Test public void codeSkipsHyphens() {
        assertEquals("AB12", TvLabel.code("ab-1234567890"));
    }

    @Test public void noCodeWithoutAValidId() {
        assertEquals("", TvLabel.code(null));
        assertEquals("", TvLabel.code(""));
        assertEquals("", TvLabel.code("含中文的编号不合法"));
    }

    @Test public void fullJoinsNameAndCode() {
        assertEquals("客厅电视-7F3A", TvLabel.full(" 客厅电视 ", ID));
    }

    @Test public void fullFallsBackToWhatIsKnown() {
        assertEquals("客厅电视", TvLabel.full("客厅电视", null));
        assertEquals("7F3A", TvLabel.full(null, ID));
        assertEquals("", TvLabel.full(null, null));
    }
}
