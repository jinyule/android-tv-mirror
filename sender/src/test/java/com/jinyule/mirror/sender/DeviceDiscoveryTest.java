package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;

import com.jinyule.mirror.proto.Discovery;
import com.jinyule.mirror.proto.Protocol;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowConnectivityManager;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@SuppressWarnings("deprecation") // Robolectric 用 NetworkInfo 设置默认网络。
public class DeviceDiscoveryTest {
    private static final String TV_HOST = "192.168.6.40";
    private static final String LIMITED_BROADCAST = "255.255.255.255";
    private static final String WIFI_BROADCAST = "192.168.7.255";

    private Context context;
    private ConnectivityManager connectivity;
    private ShadowConnectivityManager networks;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        connectivity = context.getSystemService(ConnectivityManager.class);
        networks = shadowOf(connectivity);
        networks.clearAllNetworks();
        networks.setActiveNetworkInfo(networkInfo(ConnectivityManager.TYPE_VPN));
        setProperties(connectivity.getActiveNetwork(), "10.0.0.1/24",
                NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI);
    }

    @Test public void bindsWifiBeforeBroadcastAndUnicastWhenVpnIsDefault() throws Exception {
        Network wifi = addWifi();
        try (RecordingSocket socket = new RecordingSocket()) {
            assertDiscovered(DeviceDiscovery.discover(context, 650, List.of(TV_HOST), socket, (network, ds) -> {
                assertSame(wifi, network);
                assertSame(socket, ds);
                assertTrue(socket.targets.isEmpty());
                network.bindSocket(ds);
            }));
            assertTrue(shadowOf(wifi).isSocketBound(socket));
            assertFalse(shadowOf(connectivity.getActiveNetwork()).isSocketBound(socket));
            assertEquals(Set.of(LIMITED_BROADCAST, WIFI_BROADCAST, TV_HOST), socket.targets);
        }
    }

    /** day4-shortcut：听到要找的那台就结束，不等收包窗口走完。 */
    @Test public void stopsAsSoonAsTheWantedTvAnswers() throws Exception {
        try (RecordingSocket socket = new RecordingSocket()) {
            long start = System.nanoTime();
            assertDiscovered(DeviceDiscovery.discover(context, 20_000, List.of(TV_HOST), socket, (network, ds) -> { },
                    f -> f.host.equals(TV_HOST)));
            assertTrue((System.nanoTime() - start) / 1_000_000 < 10_000);
        }
    }

    /** 第 69 节的自动更新：只发给这几台，各一个包，不广播；都答了就结束。 */
    @Test public void askSendsOnePacketToEachHostOnly() throws Exception {
        try (RecordingSocket socket = new RecordingSocket()) {
            long start = System.nanoTime();
            assertDiscovered(DeviceDiscovery.ask(context, 20_000, List.of(TV_HOST), socket, (network, ds) -> { }));
            assertTrue((System.nanoTime() - start) / 1_000_000 < 10_000);
            assertEquals(List.of(TV_HOST), socket.sent);
        }
        try (RecordingSocket socket = new RecordingSocket()) {
            assertDiscovered(DeviceDiscovery.ask(context, 900, List.of(TV_HOST, "10.0.0.41"), socket, (network, ds) -> { }));
            assertEquals("有一台没答，也不重发", List.of(TV_HOST, "10.0.0.41"), socket.sent);
        }
    }

    /** 第 69 节：同一台电视从两个地址答（网线和 Wi-Fi 都连着）。单独问时两份都要，不然认不出从记录里那个地址答的。 */
    @Test public void askKeepsAnswersFromBothAddressesOfOneTv() throws Exception {
        try (RecordingSocket socket = new RecordingSocket()) {
            socket.tvId = "11111111-1111-1111-1111-111111111111";
            socket.from.add(0, "192.0.2.41");
            List<DeviceDiscovery.Found> found = DeviceDiscovery.ask(context, 20_000, List.of("192.0.2.41", TV_HOST), socket,
                    (network, ds) -> { });
            assertEquals(2, found.size());
            assertEquals("192.0.2.41", found.get(0).host);
            assertEquals(TV_HOST, found.get(1).host);
        }
    }

    /** 正常搜索照旧：同一编号从两个地址答，只留先到的一份，列表里不会出两行。 */
    @Test public void searchKeepsOnlyTheFirstAnswerOfOneTv() throws Exception {
        try (RecordingSocket socket = new RecordingSocket()) {
            socket.tvId = "11111111-1111-1111-1111-111111111111";
            socket.from.add(0, "192.0.2.41");
            List<DeviceDiscovery.Found> found = DeviceDiscovery.discover(context, 650, List.of("192.0.2.41", TV_HOST), socket,
                    (network, ds) -> { });
            assertTrue("两个地址都答过了", socket.from.isEmpty());
            assertEquals(1, found.size());
            assertEquals("192.0.2.41", found.get(0).host);
        }
    }

    @Test public void sendsWithoutBindingWhenOnlyVpnIsAvailable() throws Exception {
        try (RecordingSocket socket = new RecordingSocket()) {
            assertDiscovered(DeviceDiscovery.discover(context, 650, List.of(TV_HOST), socket,
                    (network, ds) -> fail("没有 Wi-Fi 时不应绑定")));
            assertEquals(Set.of(LIMITED_BROADCAST, "10.0.0.255", TV_HOST), socket.targets);
        }
    }

    @Test public void sendsWhenWifiBindingFails() throws Exception {
        Network wifi = addWifi();
        try (RecordingSocket socket = new RecordingSocket()) {
            assertDiscovered(DeviceDiscovery.discover(context, 650, List.of(TV_HOST), socket, (network, ds) -> {
                assertSame(wifi, network);
                throw new IOException("Wi-Fi 网络刚断开");
            }));
            assertFalse(shadowOf(wifi).isSocketBound(socket));
            assertEquals(Set.of(LIMITED_BROADCAST, WIFI_BROADCAST, TV_HOST), socket.targets);
        }
    }

    private Network addWifi() {
        Network wifi = ShadowNetwork.newInstance(ConnectivityManager.TYPE_WIFI);
        networks.addNetwork(wifi, networkInfo(ConnectivityManager.TYPE_WIFI));
        setProperties(wifi, "192.168.6.12/23", NetworkCapabilities.TRANSPORT_WIFI);
        return wifi;
    }

    private void setProperties(Network network, String address, int... transports) {
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        for (int transport : transports) shadowOf(caps).addTransportType(transport);
        networks.setNetworkCapabilities(network, caps);
        LinkProperties links = new LinkProperties();
        LinkAddress link = ReflectionHelpers.callConstructor(LinkAddress.class, from(String.class, address));
        links.setLinkAddresses(List.of(link));
        networks.setLinkProperties(network, links);
    }

    private static NetworkInfo networkInfo(int type) {
        return ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, true);
    }

    private static void assertDiscovered(List<DeviceDiscovery.Found> found) {
        assertEquals(1, found.size());
        assertEquals(TV_HOST, found.get(0).host);
    }

    /** 记录发现报文，并给单播探测回一份应答。测试不会往真实局域网发包。 */
    private static final class RecordingSocket extends DatagramSocket {
        final Set<String> targets = new LinkedHashSet<>();
        final List<String> sent = new java.util.ArrayList<>();
        /** 从哪几个地址各答一次。 */
        final List<String> from = new java.util.ArrayList<>(List.of(TV_HOST));
        String tvId;

        RecordingSocket() throws SocketException {
            super(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        }

        @Override public void send(DatagramPacket packet) {
            assertEquals(Protocol.DISCOVERY_PORT, packet.getPort());
            assertTrue(Discovery.isRequest(packet.getData(), packet.getOffset(), packet.getLength()));
            targets.add(packet.getAddress().getHostAddress());
            sent.add(packet.getAddress().getHostAddress());
        }

        @Override public void receive(DatagramPacket packet) throws IOException {
            if (!from.isEmpty() && targets.contains(from.get(0))) {
                packet.setData(Discovery.buildResponse("示例电视", Protocol.DEFAULT_PORT, tvId));
                packet.setAddress(InetAddress.getByName(from.remove(0)));
                return;
            }
            super.receive(packet);
        }
    }
}
