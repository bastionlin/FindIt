package org.neocedrus.findit;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class LanDiscovery {
    record Server(String name, String url) {}

    interface Callback {
        void found(List<Server> servers);
    }

    private static final int UDP_PORT = 8766;
    private static final byte[] QUERY = "FINDIT_DISCOVER_V1".getBytes(StandardCharsets.UTF_8);
    private static final String MDNS_TYPE = "_findit._tcp.";

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Server> discovered = new LinkedHashMap<>();
    private WifiManager.MulticastLock multicastLock;
    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener mDnsListener;
    private DatagramSocket udpSocket;
    private Thread udpThread;
    private Runnable finishTask;
    private boolean finished;

    LanDiscovery(Context context) {
        this.context = context.getApplicationContext();
    }

    synchronized void start(Callback callback) {
        cancel();
        finished = false;
        discovered.clear();

        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi != null) {
            try {
                multicastLock = wifi.createMulticastLock("findit-lan-discovery");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            } catch (RuntimeException ignored) {
                multicastLock = null;
            }
        }

        startUdpDiscovery();
        startMdnsDiscovery();

        finishTask = () -> finish(callback);
        main.postDelayed(finishTask, 3500);
    }

    synchronized void cancel() {
        finished = true;
        if (finishTask != null) {
            main.removeCallbacks(finishTask);
            finishTask = null;
        }
        if (udpSocket != null) {
            udpSocket.close();
            udpSocket = null;
        }
        if (udpThread != null) {
            udpThread.interrupt();
            udpThread = null;
        }
        if (nsdManager != null && mDnsListener != null) {
            try {
                nsdManager.stopServiceDiscovery(mDnsListener);
            } catch (RuntimeException ignored) {
                // Discovery may have already stopped.
            }
        }
        mDnsListener = null;
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
            } catch (RuntimeException ignored) {
                // Lock already released.
            }
        }
        multicastLock = null;
    }

    private void finish(Callback callback) {
        List<Server> results;
        synchronized (this) {
            if (finished) return;
            results = new ArrayList<>(discovered.values());
            cancel();
        }
        callback.found(results);
    }

    private synchronized void record(String name, String host, int port) {
        if (finished || host == null || host.isEmpty() || port <= 0 || port > 65535) return;
        String url = "http://" + host + ":" + port;
        String label = (name == null || name.isBlank()) ? host : name.trim();
        discovered.putIfAbsent(url, new Server(label, url));
    }

    private void startUdpDiscovery() {
        try {
            DatagramSocket socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(700);
            udpSocket = socket;
            udpThread = new Thread(() -> {
                try {
                    List<InetAddress> targets = broadcastAddresses();
                    for (int attempt = 0; attempt < 2 && !finished; attempt++) {
                        for (InetAddress target : targets) {
                            try {
                                socket.send(new DatagramPacket(QUERY, QUERY.length, target, UDP_PORT));
                            } catch (IOException ignored) {
                                // Continue probing remaining interfaces.
                            }
                        }
                        byte[] buf = new byte[512];
                        long until = System.currentTimeMillis() + 1400;
                        while (!finished && System.currentTimeMillis() < until) {
                            DatagramPacket packet = new DatagramPacket(buf, buf.length);
                            try {
                                socket.receive(packet);
                                String text = new String(packet.getData(), packet.getOffset(),
                                        packet.getLength(), StandardCharsets.UTF_8);
                                JSONObject json = new JSONObject(text);
                                if ("findit".equals(json.optString("service"))) {
                                    int port = json.optInt("port", 8765);
                                    String host = json.optString("host", "");
                                    InetAddress sender = packet.getAddress();
                                    if (sender instanceof Inet4Address) {
                                        record(host, sender.getHostAddress(), port);
                                    }
                                }
                            } catch (IOException | JSONException ignored) {
                                // Socket timeout or malformed packet.
                            }
                        }
                    }
                } finally {
                    socket.close();
                }
            }, "findit-udp-discover");
            udpThread.start();
        } catch (IOException ignored) {
            // Fall back to mDNS or manual IP entry.
        }
    }

    private void startMdnsDiscovery() {
        NsdManager manager = context.getSystemService(NsdManager.class);
        if (manager == null) return;
        nsdManager = manager;
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
            @Override public void onDiscoveryStarted(String serviceType) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (finished) return;
                try {
                    @SuppressWarnings("deprecation")
                    NsdManager.ResolveListener resolver = new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) {}

                        @Override
                        public void onServiceResolved(NsdServiceInfo resolved) {
                            @SuppressWarnings("deprecation")
                            InetAddress host = resolved.getHost();
                            if (host instanceof Inet4Address) {
                                record(resolved.getServiceName(), host.getHostAddress(), resolved.getPort());
                            }
                        }
                    };
                    resolveServiceCompat(manager, serviceInfo, resolver);
                } catch (RuntimeException ignored) {
                    // Ignore busy resolver errors.
                }
            }
        };
        mDnsListener = listener;
        try {
            manager.discoverServices(MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException ignored) {
            mDnsListener = null;
        }
    }

    @SuppressWarnings("deprecation")
    private static void resolveServiceCompat(NsdManager manager, NsdServiceInfo info,
                                             NsdManager.ResolveListener listener) {
        manager.resolveService(info, listener);
    }

    private static List<InetAddress> broadcastAddresses() {
        List<InetAddress> targets = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress addr : nif.getInterfaceAddresses()) {
                    InetAddress broadcast = addr.getBroadcast();
                    if (broadcast instanceof Inet4Address && !targets.contains(broadcast)) {
                        targets.add(broadcast);
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall back to global broadcast below.
        }
        try {
            InetAddress global = InetAddress.getByName("255.255.255.255");
            if (!targets.contains(global)) targets.add(global);
        } catch (IOException ignored) {
            // Unreachable.
        }
        return targets;
    }
}
