package com.adblocker.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * خدمة VPN المحلية الأساسية (Loopback بدون سيرفر خارجي وبدون روت).
 */
public class AdBlockVpnService extends VpnService implements Runnable, TcpPacketProxy.TunWriter {

    private static final String TAG = "AdBlockVpnService";

    public static final String ACTION_START = "com.adblocker.app.action.START";
    public static final String ACTION_STOP = "com.adblocker.app.action.STOP";
    public static final String ACTION_RESTART = "com.adblocker.app.action.RESTART";
    public static final String ACTION_RELOAD_RULES = "com.adblocker.app.action.RELOAD_RULES";

    public static final String BROADCAST_STATE = "com.adblocker.app.STATE_CHANGED";
    public static final String EXTRA_RUNNING = "running";
    public static final String EXTRA_BLOCKED_TODAY = "blocked_today";
    public static final String EXTRA_TOTAL_TODAY = "total_today";

    private static final String VPN_ADDRESS = "10.0.0.2";
    private static final String VPN_DNS_SERVER = "10.0.0.1";
    private static final int VPN_MTU = 1500;

    private static final String CHANNEL_ID = "adblock_vpn_channel";
    private static final int NOTIFICATION_ID = 1001;

    private static final AtomicBoolean IS_RUNNING = new AtomicBoolean(false);

    private AppPreferences prefs;
    private StatsDbHelper dbHelper;
    private HostsLoader hostsLoader;

    private ParcelFileDescriptor vpnInterface;
    private FileOutputStream tunOutput;
    private final Object tunWriteLock = new Object();

    private Thread vpnThread;
    private FileDescriptor[] wakeupPipe;
    private ExecutorService dnsExecutor;
    private ExecutorService statsExecutor;
    private ExecutorService bgExecutor;

    private TcpPacketProxy tcpProxy;
    private UdpPacketProxy udpProxy;

    private volatile boolean running;
    private volatile long lastUiBroadcastMs = 0L;
    private volatile long lastNotifUpdateMs = 0L;

    public static boolean isRunning() {
        return IS_RUNNING.get();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new AppPreferences(this);
        dbHelper = StatsDbHelper.getInstance(this);
        hostsLoader = new HostsLoader(this);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopVpn();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RELOAD_RULES.equals(action)) {
            reloadRulesAsync();
            return START_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            stopVpn();
            startVpn();
            return START_STICKY;
        }
        startVpn();
        return START_STICKY;
    }

    private void startVpn() {
        if (running) return;

        int[] today = dbHelper.getTodayCounts();
        Notification initialNotif = buildNotification(today[0], true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, initialNotif);
        }

        bgExecutor = Executors.newSingleThreadExecutor();
        statsExecutor = Executors.newSingleThreadExecutor();
        dnsExecutor = Executors.newFixedThreadPool(8);

        bgExecutor.execute(() -> {
            hostsLoader.loadAll(dbHelper);
            checkAutoUpdateIfNeeded();

            try {
                if (!establishVpnInterface()) {
                    stopVpn();
                    stopSelf();
                    return;
                }

                wakeupPipe = Os.pipe();
                running = true;
                IS_RUNNING.set(true);
                prefs.setVpnRunning(true);

                if (prefs.isFullRouteMode()) {
                    tcpProxy = new TcpPacketProxy(this, this);
                    tcpProxy.start();
                    udpProxy = new UdpPacketProxy(this, this);
                    udpProxy.start();
                }

                vpnThread = new Thread(this, "AdBlock-VpnLoop");
                vpnThread.start();

                broadcastState(true);
                Log.i(TAG, "تم تشغيل حاجب الإعلانات بنجاح.");
            } catch (Exception e) {
                Log.e(TAG, "فشل تشغيل VPN: " + e.getMessage(), e);
                stopVpn();
                stopSelf();
            }
        });
    }

    private boolean establishVpnInterface() {
        Builder builder = new Builder();
        builder.setSession(getString(R.string.app_name));
        builder.setMtu(VPN_MTU);
        builder.addAddress(VPN_ADDRESS, 32);
        builder.addDnsServer(VPN_DNS_SERVER);

        if (prefs.isFullRouteMode()) {
            builder.addRoute("0.0.0.0", 0);
        } else {
            builder.addRoute(VPN_DNS_SERVER, 32);
        }

        try {
            builder.addDisallowedApplication(getPackageName());
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "تعذر استثناء التطبيق نفسه: " + e.getMessage());
        }

        Set<String> excludedApps = prefs.getExcludedApps();
        for (String pkg : excludedApps) {
            try {
                builder.addDisallowedApplication(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }

        builder.setBlocking(false);
        vpnInterface = builder.establish();
        if (vpnInterface == null) {
            Log.e(TAG, "Builder.establish() أعاد null.");
            return false;
        }
        tunOutput = new FileOutputStream(vpnInterface.getFileDescriptor());
        return true;
    }

    @Override
    public void run() {
        if (vpnInterface == null) return;

        FileDescriptor tunFd = vpnInterface.getFileDescriptor();
        byte[] packetBuffer = new byte[32767];

        StructPollfd tunPoll = new StructPollfd();
        tunPoll.fd = tunFd;
        tunPoll.events = (short) OsConstants.POLLIN;

        StructPollfd pipePoll = new StructPollfd();
        pipePoll.fd = wakeupPipe[0];
        pipePoll.events = (short) OsConstants.POLLIN;

        StructPollfd[] pollFds = new StructPollfd[]{tunPoll, pipePoll};

        try {
            while (running) {
                tunPoll.revents = 0;
                pipePoll.revents = 0;

                int ready;
                try {
                    ready = Os.poll(pollFds, -1);
                } catch (ErrnoException e) {
                    if (e.errno == OsConstants.EINTR) continue;
                    break;
                }
                if (ready <= 0) continue;

                if ((pipePoll.revents & OsConstants.POLLIN) != 0) {
                    break;
                }

                if ((tunPoll.revents & OsConstants.POLLIN) != 0) {
                    int length = 0;
                    while (running && (length = readFromTun(tunFd, packetBuffer)) > 0) {
                        processOutgoingPacket(packetBuffer, length);
                    }
                    if (length < 0) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            if (running) {
                Log.e(TAG, "توقفت حلقة VPN بخطأ: " + e.getMessage());
            }
        }
    }

    private int readFromTun(FileDescriptor tunFd, byte[] buffer) {
        try {
            return Os.read(tunFd, buffer, 0, buffer.length);
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) {
                return 0;
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private void processOutgoingPacket(byte[] buffer, int length) {
        int protocol = DnsPacketParser.getIpv4Protocol(buffer, length);

        if (protocol == DnsPacketParser.PROTO_UDP) {
            DnsPacketParser.DnsQuery query = DnsPacketParser.parseDnsQuery(buffer, length);
            if (query != null) {
                handleDnsQuery(buffer, query);
            } else if (udpProxy != null) {
                udpProxy.handlePacket(buffer, length);
            }
        } else if (protocol == DnsPacketParser.PROTO_TCP) {
            if (tcpProxy != null) {
                tcpProxy.handlePacket(buffer, length);
            }
        }
    }

    private void handleDnsQuery(byte[] rawPacket, DnsPacketParser.DnsQuery query) {
        boolean blocked = hostsLoader.isBlocked(query.domain);
        final String domain = query.domain;

        // تسجيل الإحصائيات خارج حلقة قراءة الحزم السريعة
        if (statsExecutor != null && !statsExecutor.isShutdown()) {
            statsExecutor.execute(() -> {
                dbHelper.recordQuery(domain, blocked);
                notifyStatsUpdatedThrottled();
            });
        }

        if (blocked) {
            byte[] fakeResponse = DnsPacketParser.buildBlockedResponse(rawPacket, query);
            writePacket(fakeResponse);
            return;
        }

        byte[] dnsPayload = new byte[query.dnsLength];
        System.arraycopy(rawPacket, query.dnsOffset, dnsPayload, 0, query.dnsLength);

        if (dnsExecutor != null && !dnsExecutor.isShutdown()) {
            dnsExecutor.execute(() -> forwardDnsToUpstream(query, dnsPayload));
        }
    }

    private void forwardDnsToUpstream(DnsPacketParser.DnsQuery query, byte[] dnsPayload) {
        String upstreamIp = resolveUpstreamDns();
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            if (!protect(socket)) {
                return;
            }
            socket.setSoTimeout(4000);

            InetAddress dnsAddr = InetAddress.getByName(upstreamIp);
            DatagramPacket outPacket = new DatagramPacket(
                    dnsPayload, dnsPayload.length, dnsAddr, DnsPacketParser.DNS_PORT);
            socket.send(outPacket);

            byte[] respBuf = new byte[4096];
            DatagramPacket inPacket = new DatagramPacket(respBuf, respBuf.length);
            socket.receive(inPacket);

            byte[] wrapped = DnsPacketParser.wrapUdpResponse(
                    query.dstIp, query.dstPort,
                    query.srcIp, query.srcPort,
                    inPacket.getData(), inPacket.getLength()
            );
            writePacket(wrapped);
        } catch (SocketException e) {
            Log.d(TAG, "SocketException أثناء تمرير DNS: " + e.getMessage());
        } catch (IOException e) {
            Log.d(TAG, "فشل استعلام DNS لـ " + query.domain + ": " + e.getMessage());
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    private String resolveUpstreamDns() {
        String chosen = prefs.getUpstreamDns();
        if (!AppPreferences.DNS_SYSTEM.equals(chosen)) {
            return chosen;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network network = cm.getActiveNetwork();
                if (network != null) {
                    LinkProperties lp = cm.getLinkProperties(network);
                    if (lp != null) {
                        for (InetAddress addr : lp.getDnsServers()) {
                            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                                String ip = addr.getHostAddress();
                                if (ip != null && !ip.equals(VPN_DNS_SERVER)) {
                                    return ip;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "8.8.8.8";
    }

    @Override
    public void writePacket(byte[] packet) {
        if (!running || tunOutput == null || packet == null) return;
        synchronized (tunWriteLock) {
            try {
                tunOutput.write(packet);
            } catch (IOException ignored) {
            }
        }
    }

    private void reloadRulesAsync() {
        if (bgExecutor == null || bgExecutor.isShutdown()) {
            bgExecutor = Executors.newSingleThreadExecutor();
        }
        bgExecutor.execute(() -> {
            hostsLoader.reloadUserRules(dbHelper);
            Log.i(TAG, "تم إعادة تحميل القوائم البيضاء والسوداء.");
        });
    }

    private void checkAutoUpdateIfNeeded() {
        if (!prefs.isAutoUpdateEnabled()) return;
        long last = prefs.getLastUpdateTimeMs();
        long dayMs = 24L * 60L * 60L * 1000L;
        if (System.currentTimeMillis() - last > dayMs) {
            hostsLoader.updateFromUrl(prefs.getBlocklistUrl());
        }
    }

    private void stopVpn() {
        if (!running && vpnInterface == null) return;
        running = false;
        IS_RUNNING.set(false);
        prefs.setVpnRunning(false);

        if (wakeupPipe != null) {
            try {
                Os.write(wakeupPipe[1], new byte[]{1}, 0, 1);
            } catch (Exception ignored) {
            }
        }

        if (tcpProxy != null) {
            tcpProxy.stop();
            tcpProxy = null;
        }
        if (udpProxy != null) {
            udpProxy.stop();
            udpProxy = null;
        }

        if (vpnInterface != null) {
            try {
                vpnInterface.close();
            } catch (IOException ignored) {
            }
            vpnInterface = null;
        }

        if (vpnThread != null) {
            try {
                vpnThread.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            vpnThread = null;
        }

        if (wakeupPipe != null) {
            try {
                Os.close(wakeupPipe[0]);
                Os.close(wakeupPipe[1]);
            } catch (ErrnoException ignored) {
            }
            wakeupPipe = null;
        }

        if (dnsExecutor != null) {
            dnsExecutor.shutdownNow();
            dnsExecutor = null;
        }
        if (statsExecutor != null) {
            statsExecutor.shutdownNow();
            statsExecutor = null;
        }
        if (bgExecutor != null) {
            bgExecutor.shutdownNow();
            bgExecutor = null;
        }

        tunOutput = null;
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        broadcastState(false);
        Log.i(TAG, "تم إيقاف حاجب الإعلانات.");
    }

    @Override
    public void onRevoke() {
        stopVpn();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        stopVpn();
        super.onDestroy();
    }

    private void notifyStatsUpdatedThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastUiBroadcastMs >= 1000L) {
            lastUiBroadcastMs = now;
            broadcastState(running);
        }
        if (now - lastNotifUpdateMs >= 2000L && running) {
            lastNotifUpdateMs = now;
            int[] today = dbHelper.getTodayCounts();
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification(today[0], true));
            }
        }
    }

    private void broadcastState(boolean isRunning) {
        int[] today = dbHelper.getTodayCounts();
        Intent i = new Intent(BROADCAST_STATE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_RUNNING, isRunning);
        i.putExtra(EXTRA_BLOCKED_TODAY, today[0]);
        i.putExtra(EXTRA_TOTAL_TODAY, today[0] + today[1]);
        sendBroadcast(i);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("يعرض حالة حاجب الإعلانات وعدد الطلبات المحظورة");
            channel.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(int blockedToday, boolean active) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, AdBlockVpnService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String text = active
                ? "تم حجب " + blockedToday + " إعلان/متعقب اليوم"
                : "الحماية متوقفة";

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(openPi)
                .addAction(0, getString(R.string.notif_action_stop), stopPi)
                .addAction(0, getString(R.string.notif_action_open), openPi)
                .build();
    }
}
