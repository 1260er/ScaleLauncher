package de.pritcloud.scalelauncher;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class PeerMeasurementTransport {
    interface Listener {
        void onMessageReceived(
                PeerTrustStore.Peer peer,
                String payload);

        void onMessageSent(
                PeerTrustStore.Peer peer,
                String messageId);

        void onPeerPresence(
                PeerTrustStore.Peer peer,
                boolean collector);

        void onError(String message);
    }

    private static final UUID SERVICE_UUID_VALUE =
            UUID.fromString(
                    "62d58d1c-1d4e-4b7e-9d6d-8e6a9053c7a1");

    private static final UUID DATA_UUID =
            UUID.fromString(
                    "62d58d1d-1d4e-4b7e-9d6d-8e6a9053c7a1");

    private static final UUID CCCD_UUID =
            UUID.fromString(
                    "00002902-0000-1000-8000-00805f9b34fb");

    private static final ParcelUuid SERVICE_UUID =
            new ParcelUuid(
                    SERVICE_UUID_VALUE);

    private static final int FRAME_START = 1;
    private static final int FRAME_CONTINUE = 2;
    private static final int MAX_MESSAGE_BYTES = 8192;
    private static final long SEND_TIMEOUT_MS = 15_000L;
    private static final long REPLY_WAIT_TIMEOUT_MS = 5_000L;
    private static final long SESSION_IDLE_TIMEOUT_MS = 3_000L;

    private final Context context;
    private final Listener listener;
    private final Handler handler =
            new Handler(
                    Looper.getMainLooper());

    private final Map<String, ReceiveState> serverReceiveStates =
            new HashMap<>();

    private final Map<String, ReceiveState> replyReceiveStates =
            new HashMap<>();

    private volatile List<PresencePeer> presencePeers =
            List.of();

    private final Set<String> notificationSubscribers =
            new HashSet<>();

    private final Map<String, BluetoothDevice> replyDevices =
            new HashMap<>();

    private final Map<String, Integer> replyMtus =
            new HashMap<>();

    private final Map<String, ReplySendState> replyStates =
            new HashMap<>();

    private BluetoothManager manager;
    private BluetoothAdapter adapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothLeScanner scanner;
    private BluetoothGattServer server;

    private boolean transportActive;
    private boolean advertisingCollector;
    private boolean advertisingActive;
    private boolean advertisingStarting;
    private boolean advertisingUpdatePending;
    private boolean advertisingRetryScheduled;
    private boolean presenceScanActive;
    private boolean sendScanActive;
    private int advertisingRetryAttempt;
    private long advertisingStartedElapsedMs;
    private long lastAdvertisingProofElapsedMs;
    private long lastPresenceResultElapsedMs;
    private long lastMatchedPresenceElapsedMs;

    private BluetoothGatt sendGatt;
    private BluetoothGattCharacteristic sendCharacteristic;
    private String sendSessionPeerDeviceId;
    private PeerTrustStore.Peer sendPeer;
    private String sendMessageId;
    private String sendPayload;
    private byte[] sendBytes;
    private byte[] sendTargetFingerprint;
    private int sendOffset;
    private int sendMtu = 23;
    private boolean sendConnecting;
    private boolean sendLastChunkFinal;
    private boolean sendAwaitingReply;
    private String sendStage = "idle";

    // BT-Diagnose 3.3.0: ausschließlich passive Zähler.
    private long diagPresenceResults;
    private long diagPresenceValid;
    private long diagPresenceTrusted;
    private long diagSendScanResults;
    private long diagSendScanMatched;
    private long diagPresenceErrors;
    private long diagSendScanErrors;
    private long diagAdvertisingErrors;
    private long diagServerConnected;
    private long diagServerDisconnected;
    private long diagClientConnected;
    private long diagClientDisconnected;
    private long diagSendStarted;
    private long diagSendCompleted;
    private long diagSendFailed;
    private long diagSendStartedMs;
    private long diagLastSendResultMs;
    private int diagLastTrustedRssi;
    private int diagLastSendRssi;

    PeerMeasurementTransport(
            Context context,
            Listener listener) {
        this.context =
                context.getApplicationContext();
        this.listener = listener;
    }

    void start() {
        refreshPresencePeers();

        if (!hasBlePermissions()) {
            reportError(
                    "Bluetooth-Berechtigungen für Peer-Transport fehlen");
            return;
        }

        manager =
                context.getSystemService(
                        BluetoothManager.class);

        adapter =
                manager == null
                        ? null
                        : manager.getAdapter();

        if (adapter == null
                || !adapter.isEnabled()) {
            reportError(
                    "Bluetooth für Peer-Transport nicht verfügbar");
            return;
        }

        advertiser =
                adapter.getBluetoothLeAdvertiser();

        scanner =
                adapter.getBluetoothLeScanner();

        if (advertiser == null
                || scanner == null) {
            reportError(
                    "BLE für Peer-Transport nicht verfügbar");
            return;
        }

        transportActive =
                true;
        sendScanActive = false;
        advertisingRetryScheduled = false;
        advertisingRetryAttempt = 0;
        advertisingStartedElapsedMs = 0L;
        lastAdvertisingProofElapsedMs = 0L;
        lastPresenceResultElapsedMs = 0L;
        lastMatchedPresenceElapsedMs = 0L;

        try {
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                transportActive = false;
                reportError("Bluetooth-Verbinden-Berechtigung fehlt");
                return;
            }

            server =
                    manager.openGattServer(
                            context,
                            serverCallback);

            if (server == null) {
                transportActive =
                        false;

                reportError(
                        "BLE-Peer-GATT-Server konnte nicht gestartet werden");
                return;
            }

            BluetoothGattService service =
                    new BluetoothGattService(
                            SERVICE_UUID_VALUE,
                            BluetoothGattService.SERVICE_TYPE_PRIMARY);

            BluetoothGattCharacteristic data =
                    new BluetoothGattCharacteristic(
                            DATA_UUID,
                            BluetoothGattCharacteristic.PROPERTY_WRITE
                                    | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                            BluetoothGattCharacteristic.PERMISSION_WRITE);

            BluetoothGattDescriptor cccd =
                    new BluetoothGattDescriptor(
                            CCCD_UUID,
                            BluetoothGattDescriptor.PERMISSION_READ
                                    | BluetoothGattDescriptor.PERMISSION_WRITE);

            data.addDescriptor(
                    cccd);

            service.addCharacteristic(
                    data);

            if (!server.addService(service)) {
                transportActive =
                        false;

                reportError(
                        "BLE-Peer-Dienst konnte nicht registriert werden");
            }
        } catch (RuntimeException exception) {
            transportActive =
                    false;

            reportError(
                    "BLE-Peer-Transport: "
                            + exception.getClass().getSimpleName());
        }
    }

    void setCollectorAdvertising(
            boolean collector) {
        if (advertisingCollector
                == collector) {
            return;
        }

        boolean previousCollector =
                advertisingCollector;

        advertisingCollector =
                collector;

        EventLog.debug(
                context,
                "Peer-Diagnose: Collector-Advertising "
                        + previousCollector
                        + " -> "
                        + collector);

        if (advertisingStarting) {
            advertisingUpdatePending =
                    true;

            EventLog.debug(
                    context,
                    "Peer-Diagnose: Advertising-Aktualisierung vorgemerkt");
            return;
        }

        if (!advertisingActive
                || advertiser == null) {
            return;
        }

        EventLog.debug(
                context,
                "Peer-Diagnose: Advertising-Neustart wegen Collector-Status");

        if (!stopAdvertisingIfPossible()) {
            advertisingUpdatePending = true;
            return;
        }

        advertisingUpdatePending = false;
        advertisingActive =
                false;
        advertisingStartedElapsedMs =
                0L;
        handler.removeCallbacks(
                advertisingRetryTask);
        advertisingRetryScheduled =
                false;
        advertisingRetryAttempt =
                0;

        startAdvertising();
    }

    boolean send(
            PeerTrustStore.Peer peer,
            String messageId,
            String payload) {
        if (peer == null
                || messageId == null
                || messageId.isBlank()
                || payload == null
                || payload.isBlank()
                || sendPeer != null) {
            return false;
        }

        if (!hasBlePermissions()
                || adapter == null
                || !adapter.isEnabled()
                || scanner == null) {
            reportError(
                    "BLE-Peer-Sendung nicht möglich");
            return false;
        }

        boolean reuseSession =
                canReuseSendSession(
                        peer);

        if (!reuseSession
                && sendGatt != null) {
            cleanupSendConnection();
            clearSendState();
        }

        try {
            String localDeviceId =
                    PeerTrustStore.localDeviceId(
                            context);

            String encrypted =
                    PeerMeasurementCrypto.encrypt(
                            localDeviceId,
                            peer.sharedSecret,
                            payload);

            byte[] bytes =
                    encrypted.getBytes(
                            StandardCharsets.UTF_8);

            if (bytes.length == 0
                    || bytes.length > MAX_MESSAGE_BYTES) {
                reportError(
                        "BLE-Peer-Nachricht ist zu groß");
                return false;
            }

            sendPeer = peer;
            sendMessageId = messageId;
            sendPayload = payload;
            sendBytes = bytes;
            sendOffset = 0;
            sendConnecting = false;
            sendLastChunkFinal = false;
            sendAwaitingReply = false;

            diagSendStarted++;
            diagSendStartedMs = SystemClock.elapsedRealtime();

            EventLog.debug(context,
                    "BT-Diag: Sendeversuch"
                            + " elapsedMs=" + diagSendStartedMs
                            + " bytes=" + bytes.length
                            + " reuse=" + reuseSession);

            if (reuseSession) {
                handler.removeCallbacks(
                        sessionIdleTimeoutTask);

                sendStage = "writing";

                EventLog.debug(
                        context,
                        context.getString(
                                R.string.log_peer_connection_reused,
                                peer.label));

                handler.postDelayed(
                        sendTimeoutTask,
                        SEND_TIMEOUT_MS);

                writeNextChunk(
                        sendGatt,
                        sendCharacteristic);

                return true;
            }

            sendMtu = 23;

            sendTargetFingerprint =
                    fingerprint(
                            peer.deviceId);

            ScanFilter filter =
                    new ScanFilter.Builder()
                            .setServiceUuid(
                                    SERVICE_UUID)
                            .build();

            ScanSettings settings =
                    new ScanSettings.Builder()
                            .setScanMode(
                                    ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build();

            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) {
                failSend("BLE-Peer-Scan-Berechtigung fehlt");
                return false;
            }

            stopPresenceScan();

            scanner.startScan(
                    List.of(filter),
                    settings,
                    scanCallback);

            sendScanActive =
                    true;
            sendStage = "scanning";

            EventLog.debug(
                    context,
                    "Peer-Transport: Suche nach "
                            + peer.label);

            handler.postDelayed(
                    sendTimeoutTask,
                    SEND_TIMEOUT_MS);

            return true;
        } catch (RuntimeException exception) {
            failSend(
                    "BLE-Peer-Sendung: "
                            + exception.getClass().getSimpleName());
            return false;
        }
    }

    boolean sendReply(
            PeerTrustStore.Peer peer,
            String messageId,
            String payload) {
        if (peer == null
                || messageId == null
                || messageId.isBlank()
                || payload == null
                || payload.isBlank()
                || server == null) {
            return false;
        }

        BluetoothDevice device =
                replyDevices.get(
                        peer.deviceId);

        if (device == null
                || !notificationSubscribers.contains(
                        device.getAddress())
                || replyStates.containsKey(
                        device.getAddress())) {
            return false;
        }

        BluetoothGattService service =
                server.getService(
                        SERVICE_UUID_VALUE);

        BluetoothGattCharacteristic characteristic =
                service == null
                        ? null
                        : service.getCharacteristic(
                                DATA_UUID);

        if (characteristic == null) {
            return false;
        }

        try {
            String localDeviceId =
                    PeerTrustStore.localDeviceId(
                            context);

            String encrypted =
                    PeerMeasurementCrypto.encrypt(
                            localDeviceId,
                            peer.sharedSecret,
                            payload);

            byte[] bytes =
                    encrypted.getBytes(
                            StandardCharsets.UTF_8);

            if (bytes.length == 0
                    || bytes.length > MAX_MESSAGE_BYTES) {
                return false;
            }

            ReplySendState state =
                    new ReplySendState(
                            peer,
                            messageId,
                            device,
                            characteristic,
                            bytes,
                            replyMtus.getOrDefault(
                                    device.getAddress(),
                                    23));

            replyStates.put(
                    device.getAddress(),
                    state);

            if (!writeNextReplyChunk(
                    state)) {
                replyStates.remove(
                        device.getAddress());
                return false;
            }

            return true;
        } catch (RuntimeException exception) {
            replyStates.remove(
                    device.getAddress());
            return false;
        }
    }

    void stop() {
        EventLog.debug(
                context,
                "Peer-Diagnose: Transport wird gestoppt");

        transportActive =
                false;
        advertisingStarting =
                false;
        advertisingUpdatePending =
                false;
        advertisingRetryScheduled =
                false;
        advertisingRetryAttempt =
                0;
        lastAdvertisingProofElapsedMs =
                0L;

        handler.removeCallbacks(
                advertisingRetryTask);

        handler.removeCallbacks(
                sendTimeoutTask);

        handler.removeCallbacks(
                replyWaitTimeoutTask);

        handler.removeCallbacks(
                sessionIdleTimeoutTask);

        stopPresenceScan();
        stopSendScan();

        if (advertiser != null && stopAdvertisingIfPossible()) {
            advertisingActive = false;
            advertisingStartedElapsedMs = 0L;
        }

        if (sendGatt != null) {
            try {
                sendGatt.close();
            } catch (SecurityException ignored) {
            } catch (RuntimeException ignored) {
            }
            sendGatt = null;
        }

        if (server != null) {
            try {
                server.clearServices();
            } catch (SecurityException ignored) {
            } catch (RuntimeException ignored) {
            }

            try {
                server.close();
            } catch (SecurityException ignored) {
            } catch (RuntimeException ignored) {
            }

            server = null;
        }

        serverReceiveStates.clear();
        replyReceiveStates.clear();
        notificationSubscribers.clear();
        replyDevices.clear();
        replyMtus.clear();
        replyStates.clear();
        clearSendState();
    }

    private final BluetoothGattServerCallback serverCallback =
            new BluetoothGattServerCallback() {
                @Override
                public void onServiceAdded(
                        int status,
                        BluetoothGattService service) {
                    runOnTransportThread(
                            () -> {
                                if (service == null
                                        || !SERVICE_UUID_VALUE.equals(
                                                service.getUuid())) {
                                    return;
                                }

                                if (status
                                        != BluetoothGatt.GATT_SUCCESS) {
                                    transportActive =
                                            false;

                                    reportError(
                                            "BLE-Peer-Dienst Status "
                                                    + status);
                                    return;
                                }

                                EventLog.debug(
                                        context,
                                        "Peer-Transport: GATT-Dienst bereit");

                                startAdvertising();
                                startPresenceScan();
                            });
                }

                @Override
                public void onCharacteristicWriteRequest(
                        BluetoothDevice device,
                        int requestId,
                        BluetoothGattCharacteristic characteristic,
                        boolean preparedWrite,
                        boolean responseNeeded,
                        int offset,
                        byte[] value) {
                    byte[] frame =
                            value == null
                                    ? null
                                    : value.clone();

                    runOnTransportThread(
                            () -> {
                                int response =
                                        BluetoothGatt.GATT_SUCCESS;

                                if (characteristic == null
                                        || !DATA_UUID.equals(
                                                characteristic.getUuid())
                                        || preparedWrite
                                        || offset != 0
                                        || !acceptFrame(
                                                device,
                                                frame,
                                                serverReceiveStates,
                                                true)) {
                                    response =
                                            BluetoothGatt.GATT_FAILURE;
                                }

                                if (responseNeeded
                                        && server != null
                                        && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                                            == PackageManager.PERMISSION_GRANTED) {
                                    try {
                                        server.sendResponse(
                                                device,
                                                requestId,
                                                response,
                                                offset,
                                                null);
                                    } catch (SecurityException exception) {
                                        reportError("BLE-Peer-GATT-Antwort: Berechtigung entzogen");
                                    }
                                }
                            });
                }

                @Override
                public void onDescriptorWriteRequest(
                        BluetoothDevice device,
                        int requestId,
                        BluetoothGattDescriptor descriptor,
                        boolean preparedWrite,
                        boolean responseNeeded,
                        int offset,
                        byte[] value) {
                    byte[] descriptorValue =
                            value == null
                                    ? null
                                    : value.clone();

                    runOnTransportThread(
                            () -> {
                                int response =
                                        BluetoothGatt.GATT_SUCCESS;

                                BluetoothGattCharacteristic characteristic =
                                        descriptor == null
                                                ? null
                                                : descriptor.getCharacteristic();

                                if (device == null
                                        || descriptor == null
                                        || !CCCD_UUID.equals(
                                                descriptor.getUuid())
                                        || characteristic == null
                                        || !DATA_UUID.equals(
                                                characteristic.getUuid())
                                        || preparedWrite
                                        || offset != 0
                                        || descriptorValue == null) {
                                    response =
                                            BluetoothGatt.GATT_FAILURE;
                                } else if (Arrays.equals(
                                        descriptorValue,
                                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                                    notificationSubscribers.add(
                                            device.getAddress());
                                } else if (Arrays.equals(
                                        descriptorValue,
                                        BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)) {
                                    notificationSubscribers.remove(
                                            device.getAddress());
                                } else {
                                    response =
                                            BluetoothGatt.GATT_FAILURE;
                                }

                                if (responseNeeded
                                        && server != null
                                        && device != null
                                        && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                                            == PackageManager.PERMISSION_GRANTED) {
                                    try {
                                        server.sendResponse(
                                                device,
                                                requestId,
                                                response,
                                                offset,
                                                null);
                                    } catch (SecurityException exception) {
                                        reportError("BLE-Peer-GATT-Antwort: Berechtigung entzogen");
                                    }
                                }
                            });
                }

                @Override
                public void onConnectionStateChange(
                        BluetoothDevice device,
                        int status,
                        int newState) {
                    runOnTransportThread(
                            () -> {
                                if (newState == BluetoothProfile.STATE_CONNECTED) {
                                    diagServerConnected++;
                                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                                    diagServerDisconnected++;
                                }

                                EventLog.debug(context,
                                        "BT-Diag: Server-GATT"
                                                + " status=" + status
                                                + " state=" + newState
                                                + " elapsedMs="
                                                + SystemClock.elapsedRealtime());

                                if (device != null
                                        && newState
                                        == BluetoothProfile.STATE_DISCONNECTED) {
                                    String address =
                                            device.getAddress();

                                    notificationSubscribers.remove(
                                            address);

                                    serverReceiveStates.remove(
                                            address);

                                    replyMtus.remove(
                                            address);

                                    replyStates.remove(
                                            address);

                                    replyDevices.entrySet().removeIf(
                                            entry -> entry.getValue() != null
                                                    && address.equals(
                                                            entry.getValue().getAddress()));
                                }
                            });
                }

                @Override
                public void onMtuChanged(
                        BluetoothDevice device,
                        int mtu) {
                    runOnTransportThread(
                            () -> {
                                if (device != null
                                        && mtu >= 23) {
                                    replyMtus.put(
                                            device.getAddress(),
                                            mtu);
                                }
                            });
                }

                @Override
                public void onNotificationSent(
                        BluetoothDevice device,
                        int status) {
                    runOnTransportThread(
                            () -> {
                                if (device == null) {
                                    return;
                                }

                                String address =
                                        device.getAddress();

                                ReplySendState state =
                                        replyStates.get(
                                                address);

                                if (state == null) {
                                    return;
                                }

                                if (status
                                        != BluetoothGatt.GATT_SUCCESS) {
                                    replyStates.remove(
                                            address);
                                    return;
                                }

                                if (state.offset
                                        >= state.bytes.length) {
                                    replyStates.remove(
                                            address);
                                    return;
                                }

                                if (!writeNextReplyChunk(
                                        state)) {
                                    replyStates.remove(
                                            address);
                                }
                            });
                }
            };

    private boolean stopAdvertisingIfPossible() {
        if (advertiser == null) {
            return false;
        }

        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED) {
            EventLog.debug(context,
                    "Peer-Diagnose: Advertising-Stopp nicht möglich – Berechtigung fehlt");
            return false;
        }

        try {
            advertiser.stopAdvertising(advertiseCallback);
            return true;
        } catch (RuntimeException exception) {
            EventLog.debug(context,
                    "Peer-Diagnose: Advertising-Stopp fehlgeschlagen – "
                            + exception.getClass().getSimpleName());
            return false;
        }
    }

    private void startAdvertising() {
        if (!transportActive
                || advertiser == null
                || advertisingActive
                || advertisingStarting) {
            return;
        }

        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED) {
            reportError("BLE-Peer-Advertising-Berechtigung fehlt");
            return;
        }

        AdvertiseSettings settings =
                new AdvertiseSettings.Builder()
                        .setAdvertiseMode(
                                AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                        .setTxPowerLevel(
                                AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                        .setConnectable(true)
                        .setTimeout(0)
                        .build();

        AdvertiseData data =
                new AdvertiseData.Builder()
                        .addServiceUuid(
                                SERVICE_UUID)
                        .setIncludeDeviceName(false)
                        .build();

        AdvertiseData response =
                new AdvertiseData.Builder()
                        .addServiceData(
                                SERVICE_UUID,
                                advertisingData(
                                        PeerTrustStore.localDeviceId(
                                                context),
                                        advertisingCollector))
                        .build();

        try {
            handler.removeCallbacks(
                    advertisingRetryTask);
            advertisingRetryScheduled =
                    false;
            advertisingStarting =
                    true;

            EventLog.debug(
                    context,
                    "Peer-Diagnose: Advertising-Start angefordert – collector="
                            + advertisingCollector);

            advertiser.startAdvertising(
                    settings,
                    data,
                    response,
                    advertiseCallback);
        } catch (RuntimeException exception) {
            advertisingStarting =
                    false;
            advertisingUpdatePending =
                    false;
            advertisingActive =
                    false;
            advertisingStartedElapsedMs =
                    0L;

            reportError(
                    "BLE-Peer-Advertising: "
                            + exception.getClass().getSimpleName());

            scheduleAdvertisingRetry();
        }
    }

    private void scheduleAdvertisingRetry() {
        if (!transportActive
                || advertiser == null
                || advertisingActive
                || advertisingStarting
                || advertisingRetryScheduled) {
            return;
        }

        long delayMs =
                PeerRetryPolicy.delayMs(
                        advertisingRetryAttempt,
                        PeerTrustStore.localDeviceId(
                                context).hashCode());

        if (advertisingRetryAttempt
                < Integer.MAX_VALUE) {
            advertisingRetryAttempt++;
        }

        advertisingRetryScheduled =
                true;

        EventLog.debug(
                context,
                "Peer-Diagnose: Advertising-Wiederanlauf in "
                        + (delayMs / 1000L)
                        + "s – Versuch "
                        + advertisingRetryAttempt);

        handler.postDelayed(
                advertisingRetryTask,
                delayMs);
    }

    private final AdvertiseCallback advertiseCallback =
            new AdvertiseCallback() {
                @Override
                public void onStartSuccess(
                        AdvertiseSettings settingsInEffect) {
                    runOnTransportThread(
                            () -> {
                                advertisingStarting =
                                        false;

                                if (!transportActive) {
                                    boolean stopped = stopAdvertisingIfPossible();
                                    advertisingActive = !stopped;
                                    advertisingStartedElapsedMs = stopped
                                            ? 0L : SystemClock.elapsedRealtime();
                                    advertisingUpdatePending = false;
                                    return;
                                }

                                advertisingActive =
                                        true;
                                advertisingStartedElapsedMs =
                                        SystemClock.elapsedRealtime();
                                handler.removeCallbacks(
                                        advertisingRetryTask);
                                advertisingRetryScheduled =
                                        false;
                                advertisingRetryAttempt =
                                        0;

                                if (advertisingUpdatePending) {
                                    if (!stopAdvertisingIfPossible()) {
                                        return;
                                    }

                                    advertisingUpdatePending = false;
                                    advertisingActive =
                                            false;
                                    advertisingStartedElapsedMs =
                                            0L;

                                    EventLog.debug(
                                            context,
                                            "Peer-Diagnose: Advertising-Neustart nach vorgemerkter Aktualisierung");

                                    startAdvertising();
                                    return;
                                }

                                EventLog.debug(
                                        context,
                                        "Peer-Transport: Advertising aktiv – collector="
                                                + advertisingCollector);
                            });
                }

                @Override
                public void onStartFailure(
                        int errorCode) {
                    runOnTransportThread(
                            () -> {
                                diagAdvertisingErrors++;
                                advertisingStarting =
                                        false;
                                advertisingUpdatePending =
                                        false;
                                advertisingActive =
                                        false;
                                advertisingStartedElapsedMs =
                                        0L;

                                reportError(
                                        "BLE-Peer-Advertising Fehler "
                                                + errorCode);

                                scheduleAdvertisingRetry();
                            });
                }
            };

    private final ScanCallback presenceScanCallback =
            new ScanCallback() {
                @Override
                public void onScanResult(
                        int callbackType,
                        ScanResult result) {
                    runOnTransportThread(
                            () -> {
                                diagPresenceResults++;

                                if (result == null
                                        || result.getScanRecord() == null) {
                                    return;
                                }

                                lastPresenceResultElapsedMs =
                                        SystemClock.elapsedRealtime();

                                byte[] advertisedData =
                                        result.getScanRecord()
                                                .getServiceData(
                                                        SERVICE_UUID);

                                if (advertisedData == null
                                        || advertisedData.length != 9
                                        || (advertisedData[8] != 0
                                            && advertisedData[8] != 1)) {
                                    return;
                                }

                                diagPresenceValid++;

                                for (PresencePeer presence :
                                        presencePeers) {
                                    if (!matchesFingerprint(
                                            advertisedData,
                                            presence.fingerprint)) {
                                        continue;
                                    }

                                    boolean collector =
                                            advertisedData[8] == 1;

                                    lastMatchedPresenceElapsedMs =
                                            lastPresenceResultElapsedMs;

                                    diagPresenceTrusted++;
                                    diagLastTrustedRssi = result.getRssi();

                                    handler.post(
                                            () -> listener.onPeerPresence(
                                                    presence.peer,
                                                    collector));

                                    return;
                                }
                            });
                }

                @Override
                public void onScanFailed(
                        int errorCode) {
                    runOnTransportThread(
                            () -> {
                                presenceScanActive =
                                        false;
                                diagPresenceErrors++;

                                EventLog.debug(
                                        context,
                                        "Peer-Diagnose: Presence-Scan Fehler "
                                                + errorCode);
                            });
                }
            };

    private final ScanCallback scanCallback =
            new ScanCallback() {
                @Override
                public void onScanResult(
                        int callbackType,
                        ScanResult result) {
                    runOnTransportThread(
                            () -> {
                                diagSendScanResults++;
                                diagLastSendResultMs =
                                        SystemClock.elapsedRealtime();

                                if (sendPeer == null
                                        || sendConnecting
                                        || result == null
                                        || result.getScanRecord() == null) {
                                    return;
                                }

                                byte[] remoteFingerprint =
                                        result.getScanRecord()
                                                .getServiceData(
                                                        SERVICE_UUID);

                                if (!matchesFingerprint(
                                        remoteFingerprint,
                                        sendTargetFingerprint)) {
                                    return;
                                }

                                diagSendScanMatched++;
                                diagLastSendRssi = result.getRssi();

                                if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                                        != PackageManager.PERMISSION_GRANTED) {
                                    failSend("BLE-Peer-Verbindungsberechtigung fehlt");
                                    return;
                                }

                                sendConnecting = true;
                                sendStage = "connecting";

                                EventLog.debug(
                                        context,
                                        "Peer-Transport: Ziel gefunden – "
                                                + sendPeer.label);

                                stopSendScan();
                                startPresenceScan();

                                try {
                                    sendGatt =
                                            result.getDevice()
                                                    .connectGatt(
                                                            context,
                                                            false,
                                                            sendCallback,
                                                            BluetoothDevice.TRANSPORT_LE);

                                    if (sendGatt == null) {
                                        failSend(
                                                "BLE-Peer-Verbindung konnte nicht gestartet werden");
                                    }
                                } catch (RuntimeException exception) {
                                    failSend(
                                            "BLE-Peer-Verbindung: "
                                                    + exception.getClass()
                                                            .getSimpleName());
                                }
                            });
                }

                @Override
                public void onScanFailed(
                        int errorCode) {
                    runOnTransportThread(
                            () -> {
                                sendScanActive =
                                        false;
                                diagSendScanErrors++;

                                failSend(
                                        "BLE-Peer-Suche Fehler "
                                                + errorCode);
                            });
                }
            };

    private final BluetoothGattCallback sendCallback =
            new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(
                        BluetoothGatt gatt,
                        int status,
                        int newState) {
                    runOnTransportThread(
                            () -> {
                                if (gatt == null
                                        || gatt != sendGatt) {
                                    return;
                                }

                                if (newState == BluetoothProfile.STATE_CONNECTED) {
                                    diagClientConnected++;
                                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                                    diagClientDisconnected++;
                                }

                                EventLog.debug(context,
                                        "BT-Diag: Client-GATT"
                                                + " status=" + status
                                                + " state=" + newState
                                                + " stage=" + sendStage
                                                + " elapsedMs="
                                                + SystemClock.elapsedRealtime());

                                if (status
                                        != BluetoothGatt.GATT_SUCCESS) {
                                    if (sendPeer != null) {
                                        failSend(
                                                "BLE-Peer-Verbindung Status "
                                                        + status);
                                    } else if (gatt == sendGatt) {
                                        cleanupSendConnection();
                                        clearSendState();
                                    }
                                    return;
                                }

                                if (newState
                                        == BluetoothProfile.STATE_CONNECTED) {
                                    sendStage = "connected";

                                    EventLog.debug(
                                            context,
                                            "Peer-Transport: Verbindung hergestellt – "
                                                    + sendPeer.label);

                                    if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                                            != PackageManager.PERMISSION_GRANTED) {
                                        failSend("BLE-Peer-Verbindungsberechtigung fehlt");
                                        return;
                                    }
                                    try {
                                        if (!gatt.requestMtu(517)) {
                                            sendStage = "discovering";
                                            gatt.discoverServices();
                                        }
                                    } catch (SecurityException exception) {
                                        failSend("BLE-Peer-Verbindungsberechtigung entzogen");
                                    }
                                } else if (newState
                                        == BluetoothProfile.STATE_DISCONNECTED) {
                                    if (sendPeer != null) {
                                        failSend(
                                                "BLE-Peer-Verbindung getrennt");
                                    } else if (gatt == sendGatt) {
                                        cleanupSendConnection();
                                        clearSendState();
                                    }
                                }
                            });
                }

                @Override
                public void onMtuChanged(
                        BluetoothGatt gatt,
                        int mtu,
                        int status) {
                    runOnTransportThread(
                            () -> {
                                if (gatt == null
                                        || gatt != sendGatt) {
                                    return;
                                }

                                if (status
                                        == BluetoothGatt.GATT_SUCCESS) {
                                    sendMtu =
                                            Math.max(
                                                    23,
                                                    mtu);
                                }

                                sendStage = "discovering";

                                EventLog.debug(
                                        context,
                                        "Peer-Transport: MTU "
                                                + sendMtu
                                                + " – Dienste werden gesucht");

                                if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                                        != PackageManager.PERMISSION_GRANTED) {
                                    failSend("BLE-Peer-Verbindungsberechtigung fehlt");
                                    return;
                                }
                                try {
                                    gatt.discoverServices();
                                } catch (SecurityException exception) {
                                    failSend("BLE-Peer-Verbindungsberechtigung entzogen");
                                }
                            });
                }

                @Override
                public void onServicesDiscovered(
                        BluetoothGatt gatt,
                        int status) {
                    runOnTransportThread(
                            () -> {
                                if (gatt == null
                                        || gatt != sendGatt) {
                                    return;
                                }

                                if (status
                                        != BluetoothGatt.GATT_SUCCESS) {
                                    failSend(
                                            "BLE-Peer-Dienste Status "
                                                    + status);
                                    return;
                                }

                                BluetoothGattService service =
                                        gatt.getService(
                                                SERVICE_UUID_VALUE);

                                BluetoothGattCharacteristic characteristic =
                                        service == null
                                                ? null
                                                : service.getCharacteristic(
                                                        DATA_UUID);

                                if (characteristic == null) {
                                    failSend(
                                            "BLE-Peer-Messwertkanal fehlt");
                                    return;
                                }

                                BluetoothGattDescriptor cccd =
                                        characteristic.getDescriptor(
                                                CCCD_UUID);

                                if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                                        != PackageManager.PERMISSION_GRANTED) {
                                    failSend("BLE-Peer-Rückkanal-Berechtigung fehlt");
                                    return;
                                }

                                try {
                                    if (cccd == null
                                            || !gatt.setCharacteristicNotification(
                                                    characteristic,
                                                    true)) {
                                        failSend(
                                                "BLE-Peer-Rückkanal konnte nicht aktiviert werden");
                                        return;
                                    }

                                    sendStage = "subscribing";

                                    boolean queued;

                                    if (Build.VERSION.SDK_INT >= 33) {
                                        queued =
                                                gatt.writeDescriptor(
                                                        cccd,
                                                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                                                        == BluetoothStatusCodes.SUCCESS;
                                    } else {
                                        cccd.setValue(
                                                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);

                                        queued =
                                                gatt.writeDescriptor(
                                                        cccd);
                                    }

                                    if (!queued) {
                                        failSend(
                                                "BLE-Peer-Rückkanal konnte nicht eingereiht werden");
                                    }
                                } catch (SecurityException exception) {
                                    failSend("BLE-Peer-Rückkanal-Berechtigung entzogen");
                                }
                            });
                }

                @Override
                public void onDescriptorWrite(
                        BluetoothGatt gatt,
                        BluetoothGattDescriptor descriptor,
                        int status) {
                    runOnTransportThread(
                            () -> {
                                if (gatt == null
                                        || gatt != sendGatt) {
                                    return;
                                }

                                if (descriptor == null
                                        || !CCCD_UUID.equals(
                                                descriptor.getUuid())) {
                                    return;
                                }

                                if (status
                                        != BluetoothGatt.GATT_SUCCESS) {
                                    failSend(
                                            "BLE-Peer-Rückkanal Status "
                                                    + status);
                                    return;
                                }

                                BluetoothGattCharacteristic characteristic =
                                        descriptor.getCharacteristic();

                                if (characteristic == null
                                        || !DATA_UUID.equals(
                                                characteristic.getUuid())) {
                                    failSend(
                                            "BLE-Peer-Messwertkanal fehlt");
                                    return;
                                }

                                sendCharacteristic =
                                        characteristic;

                                sendSessionPeerDeviceId =
                                        sendPeer == null
                                                ? null
                                                : sendPeer.deviceId;

                                sendStage = "writing";

                                EventLog.debug(
                                        context,
                                        "Peer-Transport: Datenkanal bereit – "
                                                + sendPeer.label);

                                writeNextChunk(
                                        gatt,
                                        characteristic);
                            });
                }

                @Override
                public void onCharacteristicChanged(
                        BluetoothGatt gatt,
                        BluetoothGattCharacteristic characteristic,
                        byte[] value) {
                    runOnTransportThread(
                            () -> handleReplyNotification(
                                    gatt,
                                    characteristic,
                                    value));
                }

                @SuppressWarnings("deprecation")
                @Override
                public void onCharacteristicChanged(
                        BluetoothGatt gatt,
                        BluetoothGattCharacteristic characteristic) {
                    byte[] value =
                            characteristic == null
                                    ? null
                                    : characteristic.getValue();

                    runOnTransportThread(
                            () -> handleReplyNotification(
                                    gatt,
                                    characteristic,
                                    value));
                }

                @Override
                public void onCharacteristicWrite(
                        BluetoothGatt gatt,
                        BluetoothGattCharacteristic characteristic,
                        int status) {
                    runOnTransportThread(
                            () -> {
                                if (gatt == null
                                        || gatt != sendGatt) {
                                    return;
                                }

                                if (status
                                        != BluetoothGatt.GATT_SUCCESS) {
                                    failSend(
                                            "BLE-Peer-Schreiben Status "
                                                    + status);
                                    return;
                                }

                                if (sendLastChunkFinal) {
                                    finishSend();
                                    return;
                                }

                                writeNextChunk(
                                        gatt,
                                        characteristic);
                            });
                }
            };

    private void handleReplyNotification(
            BluetoothGatt gatt,
            BluetoothGattCharacteristic characteristic,
            byte[] value) {
        if (gatt == null
                || gatt != sendGatt
                || !sendAwaitingReply
                || characteristic == null
                || !DATA_UUID.equals(
                        characteristic.getUuid())
                || value == null
                || value.length == 0) {
            return;
        }

        BluetoothDevice device =
                gatt.getDevice();

        if (!acceptFrame(
                device,
                value,
                replyReceiveStates,
                false)) {
            return;
        }

        if (!replyReceiveStates.containsKey(
                device.getAddress())) {
            finishReplyWait();
        }
    }

    private boolean writeNextReplyChunk(
            ReplySendState state) {
        if (state == null
                || server == null
                || state.offset >= state.bytes.length) {
            return false;
        }

        int maxValueLength =
                Math.min(
                        512,
                        Math.max(
                                20,
                                state.mtu - 3));

        boolean first =
                state.offset == 0;

        int headerLength =
                first ? 5 : 1;

        int dataLength =
                Math.min(
                        maxValueLength - headerLength,
                        state.bytes.length - state.offset);

        if (dataLength <= 0) {
            return false;
        }

        byte[] frame =
                new byte[
                        headerLength
                                + dataLength];

        frame[0] =
                (byte) (first
                        ? FRAME_START
                        : FRAME_CONTINUE);

        if (first) {
            int total =
                    state.bytes.length;

            frame[1] =
                    (byte) (total >>> 24);
            frame[2] =
                    (byte) (total >>> 16);
            frame[3] =
                    (byte) (total >>> 8);
            frame[4] =
                    (byte) total;
        }

        System.arraycopy(
                state.bytes,
                state.offset,
                frame,
                headerLength,
                dataLength);

        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            reportError("BLE-Peer-Rückkanal-Berechtigung fehlt");
            return false;
        }

        boolean queued;

        try {
            if (Build.VERSION.SDK_INT >= 33) {
                queued =
                        server.notifyCharacteristicChanged(
                                state.device,
                                state.characteristic,
                                false,
                                frame)
                                == BluetoothStatusCodes.SUCCESS;
            } else {
                state.characteristic.setValue(
                        frame);

                queued =
                        server.notifyCharacteristicChanged(
                                state.device,
                                state.characteristic,
                                false);
            }
        } catch (SecurityException exception) {
            reportError("BLE-Peer-Rückkanal-Berechtigung entzogen");
            return false;
        }

        if (queued) {
            state.offset +=
                    dataLength;
        }

        return queued;
    }

    private void writeNextChunk(
            BluetoothGatt gatt,
            BluetoothGattCharacteristic characteristic) {
        if (sendBytes == null
                || sendOffset >= sendBytes.length) {
            failSend(
                    "BLE-Peer-Sendedaten fehlen");
            return;
        }

        int maxValueLength =
                Math.min(
                        512,
                        Math.max(
                                20,
                                sendMtu - 3));

        boolean first =
                sendOffset == 0;

        int headerLength =
                first ? 5 : 1;

        int dataLength =
                Math.min(
                        maxValueLength - headerLength,
                        sendBytes.length - sendOffset);

        if (dataLength <= 0) {
            failSend(
                    "BLE-Peer-MTU zu klein");
            return;
        }

        byte[] frame =
                new byte[
                        headerLength
                                + dataLength];

        frame[0] =
                (byte) (first
                        ? FRAME_START
                        : FRAME_CONTINUE);

        if (first) {
            int total =
                    sendBytes.length;

            frame[1] =
                    (byte) (total >>> 24);
            frame[2] =
                    (byte) (total >>> 16);
            frame[3] =
                    (byte) (total >>> 8);
            frame[4] =
                    (byte) total;
        }

        System.arraycopy(
                sendBytes,
                sendOffset,
                frame,
                headerLength,
                dataLength);

        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            failSend("BLE-Peer-Schreibberechtigung fehlt");
            return;
        }

        boolean queued;

        try {
            if (Build.VERSION.SDK_INT >= 33) {
                queued =
                        gatt.writeCharacteristic(
                                characteristic,
                                frame,
                                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                                == BluetoothStatusCodes.SUCCESS;
            } else {
                characteristic.setWriteType(
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);

                characteristic.setValue(
                        frame);

                queued =
                        gatt.writeCharacteristic(
                                characteristic);
            }
        } catch (SecurityException exception) {
            failSend("BLE-Peer-Schreibberechtigung entzogen");
            return;
        }

        if (!queued) {
            failSend(
                    "BLE-Peer-Schreiben konnte nicht eingereiht werden");
            return;
        }

        sendOffset +=
                dataLength;

        sendLastChunkFinal =
                sendOffset
                        >= sendBytes.length;
    }

    private boolean acceptFrame(
            BluetoothDevice device,
            byte[] frame,
            Map<String, ReceiveState> states,
            boolean registerReplyDevice) {
        if (device == null
                || frame == null
                || frame.length < 2) {
            return false;
        }

        String address =
                device.getAddress();

        int type =
                frame[0] & 0xff;

        ReceiveState state;

        if (type == FRAME_START) {
            if (frame.length < 6) {
                return false;
            }

            int total =
                    ((frame[1] & 0xff) << 24)
                            | ((frame[2] & 0xff) << 16)
                            | ((frame[3] & 0xff) << 8)
                            | (frame[4] & 0xff);

            if (total <= 0
                    || total > MAX_MESSAGE_BYTES) {
                states.remove(
                        address);
                return false;
            }

            state =
                    new ReceiveState(
                            total);

            states.put(
                    address,
                    state);

            state.buffer.write(
                    frame,
                    5,
                    frame.length - 5);
        } else if (type
                == FRAME_CONTINUE) {
            state =
                    states.get(
                            address);

            if (state == null) {
                return false;
            }

            state.buffer.write(
                    frame,
                    1,
                    frame.length - 1);
        } else {
            return false;
        }

        if (state.buffer.size()
                > state.expectedLength) {
            states.remove(
                    address);
            return false;
        }

        if (state.buffer.size()
                < state.expectedLength) {
            return true;
        }

        states.remove(
                address);

        String encrypted =
                new String(
                        state.buffer.toByteArray(),
                        StandardCharsets.UTF_8);

        String senderDeviceId =
                PeerMeasurementCrypto.senderDeviceId(
                        encrypted);

        if (senderDeviceId == null) {
            return false;
        }

        PeerTrustStore.Peer peer =
                PeerTrustRoomStore.find(
                        context,
                        senderDeviceId);

        if (peer == null) {
            return false;
        }

        String payload =
                PeerMeasurementCrypto.decryptPlaintext(
                        encrypted,
                        peer);

        if (payload == null
                || payload.isBlank()) {
            return false;
        }

        if (registerReplyDevice) {
            lastAdvertisingProofElapsedMs =
                    SystemClock.elapsedRealtime();

            replyDevices.put(
                    peer.deviceId,
                    device);
        }

        EventLog.debug(
                context,
                "Peer-Transport: Nachricht empfangen von "
                        + peer.label);

        handler.post(
                () -> listener.onMessageReceived(
                        peer,
                        payload));

        return true;
    }

    private void finishSend() {
        diagSendCompleted++;

        EventLog.debug(context,
                "BT-Diag: Transport-Schreibabschluss"
                        + " durationMs="
                        + Math.max(0L,
                                SystemClock.elapsedRealtime()
                                        - diagSendStartedMs)
                        + " stage=" + sendStage
                        + " (kein Anwendungs-ACK)");

        PeerTrustStore.Peer peer =
                sendPeer;

        String messageId =
                sendMessageId;

        handler.removeCallbacks(
                sendTimeoutTask);

        sendAwaitingReply = true;
        sendStage = "awaiting_reply";

        handler.postDelayed(
                replyWaitTimeoutTask,
                REPLY_WAIT_TIMEOUT_MS);

        if (peer != null
                && messageId != null) {
            EventLog.debug(
                    context,
                    "Peer-Transport: Nachricht gesendet an "
                            + peer.label);

            handler.post(
                    () -> listener.onMessageSent(
                            peer,
                            messageId));
        }
    }

    private void finishReplyWait() {
        handler.removeCallbacks(
                replyWaitTimeoutTask);

        clearActiveSendState();

        if (sendGatt != null
                && sendCharacteristic != null
                && sendSessionPeerDeviceId != null) {
            handler.removeCallbacks(
                    sessionIdleTimeoutTask);

            handler.postDelayed(
                    sessionIdleTimeoutTask,
                    SESSION_IDLE_TIMEOUT_MS);

            return;
        }

        cleanupSendConnection();
        clearSendState();
    }

    private void failSend(
            String message) {
        diagSendFailed++;

        EventLog.debug(context,
                "BT-Diag: Sendefehler"
                        + " durationMs="
                        + Math.max(0L,
                                SystemClock.elapsedRealtime()
                                        - diagSendStartedMs)
                        + " stage=" + sendStage
                        + " cause=" + message);

        cleanupSendConnection();
        clearSendState();
        startPresenceScan();
        reportError(
                message);
    }

    private void cleanupSendConnection() {
        handler.removeCallbacks(
                sendTimeoutTask);

        handler.removeCallbacks(
                replyWaitTimeoutTask);

        handler.removeCallbacks(
                sessionIdleTimeoutTask);

        stopSendScan();

        BluetoothGatt gatt =
                sendGatt;

        sendGatt = null;
        sendCharacteristic = null;
        sendSessionPeerDeviceId = null;

        if (gatt != null) {
            try {
                gatt.close();
            } catch (SecurityException ignored) {
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void clearActiveSendState() {
        replyReceiveStates.clear();
        sendPeer = null;
        sendMessageId = null;
        sendPayload = null;
        sendBytes = null;
        sendTargetFingerprint = null;
        sendOffset = 0;
        sendConnecting = false;
        sendLastChunkFinal = false;
        sendAwaitingReply = false;
        sendStage =
                sendGatt == null
                        ? "idle"
                        : "session_idle";
    }

    private void clearSendState() {
        clearActiveSendState();
        sendMtu = 23;
        sendCharacteristic = null;
        sendSessionPeerDeviceId = null;
        sendStage = "idle";
    }

    private boolean canReuseSendSession(
            PeerTrustStore.Peer peer) {
        return peer != null
                && sendPeer == null
                && sendGatt != null
                && sendCharacteristic != null
                && sendSessionPeerDeviceId != null
                && sendSessionPeerDeviceId.equals(
                        peer.deviceId);
    }

    private void startPresenceScan() {
        if (!transportActive
                || presenceScanActive
                || adapter == null
                || !adapter.isEnabled()
                || scanner == null
                || !hasBlePermissions()
                || context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        ScanFilter filter =
                new ScanFilter.Builder()
                        .setServiceUuid(
                                SERVICE_UUID)
                        .build();

        ScanSettings settings =
                new ScanSettings.Builder()
                        .setScanMode(
                                ScanSettings.SCAN_MODE_LOW_POWER)
                        .build();

        try {
            scanner.startScan(
                    List.of(filter),
                    settings,
                    presenceScanCallback);

            presenceScanActive =
                    true;

            EventLog.debug(
                    context,
                    "Peer-Diagnose: Presence-Scan gestartet");
        } catch (RuntimeException exception) {
            presenceScanActive =
                    false;

            EventLog.debug(
                    context,
                    "Peer-Diagnose: Presence-Scan Start fehlgeschlagen – "
                            + exception.getClass().getSimpleName());
        }
    }

    private void stopPresenceScan() {
        if (!presenceScanActive
                || scanner == null) {
            return;
        }

        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED) {
            try {
                scanner.stopScan(
                        presenceScanCallback);
            } catch (RuntimeException ignored) {
            }
        }

        presenceScanActive =
                false;

        EventLog.debug(
                context,
                "Peer-Diagnose: Presence-Scan gestoppt");
    }

    private void stopSendScan() {
        boolean wasActive =
                sendScanActive;

        if (scanner == null) {
            sendScanActive =
                    false;
            return;
        }

        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED) {
            try {
                scanner.stopScan(
                        scanCallback);
            } catch (RuntimeException ignored) {
            }
        }

        sendScanActive =
                false;

        if (wasActive) {
            EventLog.debug(
                    context,
                    "Peer-Diagnose: Send-Scan gestoppt – stage="
                            + sendStage);
        }
    }

    void logDiagnosticState() {
        long now =
                SystemClock.elapsedRealtime();

        EventLog.debug(
                context,
                "Peer-Diagnose: active="
                        + transportActive
                        + " advertising="
                        + advertisingActive
                        + " advertisingStarting="
                        + advertisingStarting
                        + " collector="
                        + advertisingCollector
                        + " advertisingAge="
                        + elapsedAge(now, advertisingStartedElapsedMs)
                        + " advertisingProofAge="
                        + elapsedAge(now, lastAdvertisingProofElapsedMs)
                        + " advertisingRetry="
                        + advertisingRetryScheduled
                        + " presenceScan="
                        + presenceScanActive
                        + " lastPresence="
                        + elapsedAge(now, lastPresenceResultElapsedMs)
                        + " lastMatchedPeer="
                        + elapsedAge(now, lastMatchedPresenceElapsedMs)
                        + " sendScan="
                        + sendScanActive
                        + " sendStage="
                        + sendStage
                        + " sendGatt="
                        + (sendGatt != null));

        EventLog.debug(context,
                "BT-Diag: Scan-Zähler"
                        + " elapsedMs=" + now
                        + " presenceResults=" + diagPresenceResults
                        + " valid=" + diagPresenceValid
                        + " trusted=" + diagPresenceTrusted
                        + " presenceErrors=" + diagPresenceErrors
                        + " trustedRssi=" + diagLastTrustedRssi
                        + " sendResults=" + diagSendScanResults
                        + " sendMatched=" + diagSendScanMatched
                        + " sendErrors=" + diagSendScanErrors
                        + " sendRssi=" + diagLastSendRssi
                        + " sendResultAge="
                        + elapsedAge(now, diagLastSendResultMs));

        EventLog.debug(context,
                "BT-Diag: Transport-Zähler"
                        + " btEnabled="
                        + (adapter != null && adapter.isEnabled())
                        + " permissions=" + hasBlePermissions()
                        + " advErrors=" + diagAdvertisingErrors
                        + " serverConnected=" + diagServerConnected
                        + " serverDisconnected=" + diagServerDisconnected
                        + " clientConnected=" + diagClientConnected
                        + " clientDisconnected=" + diagClientDisconnected
                        + " sendStarted=" + diagSendStarted
                        + " writeCompleted=" + diagSendCompleted
                        + " sendFailed=" + diagSendFailed);
    }

    private static String elapsedAge(
            long now,
            long timestamp) {
        if (timestamp <= 0L) {
            return "-";
        }

        return Math.max(
                        0L,
                        (now - timestamp) / 1000L)
                + "s";
    }

    private boolean hasBlePermissions() {
        return context.checkSelfPermission(
                        Manifest.permission.BLUETOOTH_SCAN)
                        == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(
                        Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(
                        Manifest.permission.BLUETOOTH_ADVERTISE)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private void runOnTransportThread(
            Runnable action) {
        if (Looper.myLooper()
                == handler.getLooper()) {
            action.run();
        } else {
            handler.post(action);
        }
    }

    private void reportError(
            String message) {
        handler.post(
                () -> listener.onError(
                        message));
    }

    private final Runnable advertisingRetryTask =
            () -> {
                advertisingRetryScheduled =
                        false;

                if (!transportActive
                        || advertisingActive
                        || advertisingStarting
                        || adapter == null
                        || !adapter.isEnabled()
                        || !hasBlePermissions()) {
                    return;
                }

                startAdvertising();
            };

    private final Runnable sessionIdleTimeoutTask =
            () -> {
                if (sendPeer == null
                        && sendGatt != null) {
                    cleanupSendConnection();
                    clearSendState();
                }
            };

    private final Runnable replyWaitTimeoutTask =
            () -> {
                if (sendAwaitingReply) {
                    finishReplyWait();
                }
            };

    private final Runnable sendTimeoutTask =
            () -> {
                if (sendPeer != null) {
                    failSend(
                            "BLE-Peer-Sendung Zeitlimit überschritten (Stufe: "
                                    + sendStage
                                    + ")");
                }
            };

    boolean recoverVisibilityAfterPresenceLoss() {
        return recoverVisibility(
                "Sichtbarkeits-Recovery nach verlorener Collector-Präsenz");
    }

    void ensureVisibilityHealth() {
        if (!transportActive
                || presencePeers.isEmpty()
                || lastMatchedPresenceElapsedMs <= 0L) {
            return;
        }

        long now =
                SystemClock.elapsedRealtime();

        if (!PeerVisibilityHealthPolicy.shouldRecover(
                now,
                lastMatchedPresenceElapsedMs)) {
            return;
        }

        long silenceSeconds =
                Math.max(
                        0L,
                        (now - lastMatchedPresenceElapsedMs)
                                / 1000L);

        if (!recoverVisibility(
                "Sichtbarkeits-Recovery nach Peer-Stille ("
                        + silenceSeconds
                        + " s)")) {
            EventLog.debug(
                    context,
                    "Peer-Diagnose: Peer-Health-Recovery verschoben – Peer-Transport beschäftigt");
        }
    }

    private boolean recoverVisibility(
            String reason) {
        if (!transportActive
                || adapter == null
                || !adapter.isEnabled()
                || !hasBlePermissions()
                || advertisingStarting
                || sendPeer != null
                || sendScanActive
                || sendGatt != null
                || !serverReceiveStates.isEmpty()
                || !replyStates.isEmpty()) {
            return false;
        }

        EventLog.debug(
                context,
                "Peer-Diagnose: "
                        + reason);

        if (advertiser != null && !stopAdvertisingIfPossible()) {
            return false;
        }

        stopPresenceScan();

        handler.removeCallbacks(
                advertisingRetryTask);
        advertisingRetryScheduled =
                false;
        advertisingRetryAttempt =
                0;

        advertisingActive =
                false;
        advertisingStarting =
                false;
        advertisingUpdatePending =
                false;
        advertisingStartedElapsedMs =
                0L;
        lastAdvertisingProofElapsedMs =
                0L;
        lastPresenceResultElapsedMs =
                0L;
        lastMatchedPresenceElapsedMs =
                0L;

        advertiser =
                adapter.getBluetoothLeAdvertiser();
        scanner =
                adapter.getBluetoothLeScanner();

        if (advertiser == null
                || scanner == null) {
            reportError(
                    "BLE-Peer-Sichtbarkeits-Recovery nicht möglich");
            return false;
        }

        startAdvertising();
        startPresenceScan();

        return true;
    }

    void ensureAdvertising() {
        if (!transportActive
                || adapter == null
                || !adapter.isEnabled()
                || advertiser == null
                || !hasBlePermissions()
                || advertisingStarting) {
            return;
        }

        if (advertisingUpdatePending && advertisingActive) {
            if (sendPeer != null
                    || !serverReceiveStates.isEmpty()
                    || !replyStates.isEmpty()) {
                return;
            }

            if (!stopAdvertisingIfPossible()) {
                return;
            }

            advertisingUpdatePending = false;
            advertisingActive = false;
            advertisingStartedElapsedMs = 0L;
            handler.removeCallbacks(advertisingRetryTask);
            advertisingRetryScheduled = false;
            advertisingRetryAttempt = 0;

            startAdvertising();
            return;
        }

        if (!advertisingActive) {
            scheduleAdvertisingRetry();
            return;
        }

        long now =
                SystemClock.elapsedRealtime();

        if (!PeerAdvertisingRecoveryPolicy.shouldRenew(
                now,
                advertisingStartedElapsedMs,
                lastAdvertisingProofElapsedMs)) {
            return;
        }

        if (sendPeer != null
                || !serverReceiveStates.isEmpty()
                || !replyStates.isEmpty()) {
            return;
        }

        EventLog.debug(
                context,
                "Peer-Diagnose: Advertising-Lease abgelaufen – kontrollierter Neustart");

        handler.removeCallbacks(
                advertisingRetryTask);
        advertisingRetryScheduled =
                false;
        advertisingRetryAttempt =
                0;

        if (!stopAdvertisingIfPossible()) {
            return;
        }

        advertisingActive =
                false;
        advertisingStartedElapsedMs =
                0L;

        startAdvertising();
    }

    void ensurePresenceScan() {
        if ("scanning".equals(sendStage)) {
            return;
        }

        startPresenceScan();
    }

    void refreshPresencePeers() {
        List<PresencePeer> refreshed =
                new ArrayList<>();

        for (PeerTrustStore.Peer peer :
                PeerTrustRoomStore.load(
                        context)) {
            refreshed.add(
                    new PresencePeer(
                            peer,
                            fingerprint(
                                    peer.deviceId)));
        }

        presencePeers =
                List.copyOf(
                        refreshed);
    }

    private static byte[] advertisingData(
            String deviceId,
            boolean collector) {
        byte[] fingerprint =
                fingerprint(
                        deviceId);

        byte[] data =
                Arrays.copyOf(
                        fingerprint,
                        fingerprint.length + 1);

        data[fingerprint.length] =
                collector
                        ? (byte) 1
                        : (byte) 0;

        return data;
    }

    private static boolean matchesFingerprint(
            byte[] advertisedData,
            byte[] targetFingerprint) {
        if (advertisedData == null
                || targetFingerprint == null
                || advertisedData.length
                < targetFingerprint.length) {
            return false;
        }

        for (int index = 0;
             index < targetFingerprint.length;
             index++) {
            if (advertisedData[index]
                    != targetFingerprint[index]) {
                return false;
            }
        }

        return true;
    }

    private static byte[] fingerprint(
            String deviceId) {
        try {
            byte[] digest =
                    MessageDigest.getInstance(
                                    "SHA-256")
                            .digest(
                                    deviceId.getBytes(
                                            StandardCharsets.UTF_8));

            return Arrays.copyOf(
                    digest,
                    8);
        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Could not create peer fingerprint",
                    exception);
        }
    }

    private static final class PresencePeer {
        final PeerTrustStore.Peer peer;
        final byte[] fingerprint;

        PresencePeer(
                PeerTrustStore.Peer peer,
                byte[] fingerprint) {
            this.peer =
                    peer;
            this.fingerprint =
                    fingerprint;
        }
    }

    private static final class ReplySendState {
        final PeerTrustStore.Peer peer;
        final String messageId;
        final BluetoothDevice device;
        final BluetoothGattCharacteristic characteristic;
        final byte[] bytes;
        final int mtu;
        int offset;

        ReplySendState(
                PeerTrustStore.Peer peer,
                String messageId,
                BluetoothDevice device,
                BluetoothGattCharacteristic characteristic,
                byte[] bytes,
                int mtu) {
            this.peer = peer;
            this.messageId = messageId;
            this.device = device;
            this.characteristic = characteristic;
            this.bytes = bytes;
            this.mtu =
                    Math.max(
                            23,
                            mtu);
        }
    }

    private static final class ReceiveState {
        final int expectedLength;
        final ByteArrayOutputStream buffer =
                new ByteArrayOutputStream();

        ReceiveState(
                int expectedLength) {
            this.expectedLength =
                    expectedLength;
        }
    }
}
