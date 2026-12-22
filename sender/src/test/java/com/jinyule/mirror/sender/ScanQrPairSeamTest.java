package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 接缝（今晚总集成）：扫码添加的电视能直接拿去做二维码配对。
 * <ul>
 *   <li>扫到后它的地址进下一次搜索的单播目标（{@link ScanAdded#hosts}），电视的应答带 {@code pairQr}；</li>
 *   <li>扫到后它被选中，二维码配对的候选里排第一（按 tvId 认，应答从码里另一个地址回来也认得上）；</li>
 *   <li>候选变成引擎的 {@link VdBuiltinActions.QrTarget}：地址、端口、电视名和 id 都是应答里的；</li>
 *   <li>应答没带 pairQr 的老电视不进候选（发现码本身不带能力，要等应答确认）。</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class ScanQrPairSeamTest {
    private static final String ID = "22222222-2222-2222-2222-222222222222";

    @Before public void setUp() { ScanAdded.clear(); }
    @After public void tearDown() { ScanAdded.clear(); }

    private static TvList.Item scan(String hosts, String phoneIp) {
        String code = DiscoveryQr.buildLegacy(Arrays.asList(hosts.split(",")), 27183, ID, "示例电视", "ABCD2345");
        DiscoveryQr.Info info = DiscoveryQr.parse(code);
        assertNotNull(info);
        List<int[]> nets = Collections.singletonList(new int[] {ScanAdded.ipv4(phoneIp), 24});
        return ScanAdded.add(info, ScanAdded.pickHost(info.hosts, nets), 1_000);
    }

    @Test public void scannedTvBecomesFirstQrCandidateAndTarget() {
        TvList.Item scanned = scan("10.8.0.5,10.0.0.96", "10.0.0.93");
        assertEquals("10.0.0.96", scanned.target.host);
        assertTrue("扫到的地址进单播", ScanAdded.hosts().contains("10.0.0.96"));

        // 单播后的应答：扫到的那台带 pairQr；另一台也支持但没选中；还有一台老电视
        List<DeviceDiscovery.Found> found = Arrays.asList(
                new DeviceDiscovery.Found("备用电视", "10.0.0.97", 27183, "33333333-3333-3333-3333-333333333333", 1),
                new DeviceDiscovery.Found("老电视", "10.0.0.98", 27183, null, 0),
                new DeviceDiscovery.Found("示例电视", "10.0.0.96", 27183, ID, 1));
        List<VdBuiltinUi.QrTv> tvs = TvList.qrCandidates(found, null, TvList.qrSelectKey(scanned),
                Collections.emptyList());
        assertEquals(2, tvs.size());
        VdBuiltinUi.QrTv first = tvs.get(0);
        assertEquals("10.0.0.96", first.host);
        assertEquals(ID, first.tvId);

        VdBuiltinActions.QrTarget t = VdBuiltinUi.target(RuntimeEnvironment.getApplication(), first);
        assertEquals("10.0.0.96", t.host);
        assertEquals(27183, t.port);
        assertEquals("和电视上写的一样，带短号", "示例电视-2222", t.tvName);
        assertEquals(ID, t.tvId);
    }

    @Test public void replyFromOtherAddressStillMatchesScannedTv() {
        TvList.Item scanned = scan("10.0.0.96,10.8.0.5", "10.0.0.93");
        // 应答从码里的另一个地址回来（多网卡电视）：按 tvId 认
        List<DeviceDiscovery.Found> found = Arrays.asList(
                new DeviceDiscovery.Found("备用电视", "10.0.0.97", 27183, "33333333-3333-3333-3333-333333333333", 1),
                new DeviceDiscovery.Found("示例电视", "10.8.0.5", 27183, ID, 1));
        List<VdBuiltinUi.QrTv> tvs = TvList.qrCandidates(found, null, TvList.qrSelectKey(scanned),
                Collections.emptyList());
        assertEquals(ID, tvs.get(0).tvId);
        assertEquals("10.8.0.5", tvs.get(0).host);
    }
}
