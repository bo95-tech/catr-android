package com.bo95tech.catr;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native USB-serial bridge exposed to the page as window.CatrUSB.
 *
 * Android's USB host API may claim an interface with force=true, which detaches the
 * ch341 kernel driver. A web page cannot do that, which is why WebUSB fails on this
 * phone with "Unable to claim interface".
 */
public class UsbBridge {

    private static final String TAG = "CatrUSB";
    private static final String ACTION_USB_PERMISSION = "com.bo95tech.catr.USB_PERMISSION";
    private static final int TIMEOUT_MS = 5000;

    /* CH340, FTDI, CP210x, PL2303 */
    private static final int[] KNOWN_VIDS = {0x1A86, 0x0403, 0x10C4, 0x067B};

    private final Activity activity;
    private final WebView webView;
    private final UsbManager manager;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();
    private final BroadcastReceiver receiver;

    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UsbInterface usbInterface;
    private UsbEndpoint epOut;
    private UsbEndpoint epIn;
    private boolean connected = false;
    private int baudRate = 9600;
    private String pendingConnectId = null;

    public UsbBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        this.manager = (UsbManager) activity.getSystemService(Context.USB_SERVICE);

        this.receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (ACTION_USB_PERMISSION.equals(action)) {
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    String id;
                    synchronized (lock) {
                        id = pendingConnectId;
                        pendingConnectId = null;
                    }
                    if (id == null) return;
                    if (granted) {
                        final String connectId = id;
                        final int baud = baudRate;
                        io.execute(() -> openAndInit(connectId, baud));
                    } else {
                        replyError(id, "SecurityError", "USB permission was denied on the phone. Allow access when the dialog appears.");
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                    UsbDevice gone = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    handleDetach(gone);
                }
            }
        };

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                activity.registerReceiver(receiver, filter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "registerReceiver failed: " + t);
        }
    }

    public void destroy() {
        try {
            activity.unregisterReceiver(receiver);
        } catch (Throwable ignored) {
        }
        closeQuietly();
        io.shutdownNow();
    }

    /* ---------------------------------------------------------------- JS API */

    @JavascriptInterface
    public String info() {
        try {
            JSONObject o = new JSONObject();
            UsbDevice d;
            synchronized (lock) {
                d = device != null ? device : findDevice();
            }
            if (d != null) {
                o.put("devicePresent", true);
                o.put("vendorId", d.getVendorId());
                o.put("productId", d.getProductId());
                o.put("productName", safe(d.getProductName()));
                o.put("manufacturerName", safe(d.getManufacturerName()));
                o.put("serialNumber", safe(d.getSerialNumber()));
            } else {
                o.put("devicePresent", false);
            }
            synchronized (lock) {
                o.put("connected", connected);
                o.put("baudRate", baudRate);
                o.put("interfaceNumber", usbInterface != null ? usbInterface.getInterfaceNumber() : 0);
                o.put("interfaceClass", usbInterface != null ? usbInterface.getInterfaceClass() : 255);
                JSONArray eps = new JSONArray();
                if (usbInterface != null) {
                    for (int i = 0; i < usbInterface.getEndpointCount(); i++) {
                        UsbEndpoint ep = usbInterface.getEndpoint(i);
                        if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                        JSONObject e = new JSONObject();
                        e.put("number", ep.getEndpointNumber());
                        e.put("direction", ep.getDirection() == UsbConstants.USB_DIR_IN ? "in" : "out");
                        e.put("address", ep.getAddress());
                        eps.put(e);
                    }
                }
                o.put("endpoints", eps);
            }
            return o.toString();
        } catch (Throwable t) {
            return "{\"devicePresent\":false,\"error\":\"" + escape(String.valueOf(t.getMessage())) + "\"}";
        }
    }

    @JavascriptInterface
    public void connect(final String id, final int baud) {
        io.execute(() -> doConnect(id, baud));
    }

    @JavascriptInterface
    public void claim(final String id, final int interfaceNumber) {
        io.execute(() -> {
            try {
                UsbDeviceConnection c;
                UsbInterface iface;
                synchronized (lock) {
                    c = connection;
                    iface = usbInterface;
                }
                if (c == null || iface == null) {
                    replyError(id, "NotFoundError", "Device is not open.");
                    return;
                }
                boolean ok = c.claimInterface(iface, true);
                if (!ok) {
                    replyError(id, "NetworkError", "Unable to claim interface " + interfaceNumber + ".");
                    return;
                }
                replyOk(id, null);
            } catch (Throwable t) {
                replyError(id, "NetworkError", msg(t));
            }
        });
    }

    @JavascriptInterface
    public void release(final String id, final int interfaceNumber) {
        io.execute(() -> replyOk(id, null));
    }

    @JavascriptInterface
    public void controlOut(final String id, final String type, final String recipient,
                           final int request, final int value, final int index, final String hexData) {
        io.execute(() -> {
            try {
                UsbDeviceConnection c;
                synchronized (lock) {
                    c = connection;
                }
                if (c == null) {
                    replyError(id, "NotFoundError", "Device is not open.");
                    return;
                }
                byte[] data = hexToBytes(hexData);
                int requestType = requestType(type, recipient, false);
                int r = c.controlTransfer(requestType, request, value, index, data, data == null ? 0 : data.length, TIMEOUT_MS);
                if (r < 0) {
                    replyError(id, "NetworkError", "Control transfer failed (request 0x" + Integer.toHexString(request) + ").");
                    return;
                }
                JSONObject v = new JSONObject();
                v.put("bytesWritten", data == null ? 0 : data.length);
                replyOk(id, v);
            } catch (Throwable t) {
                replyError(id, "NetworkError", msg(t));
            }
        });
    }

    @JavascriptInterface
    public void controlIn(final String id, final String type, final String recipient,
                          final int request, final int value, final int index, final int length) {
        io.execute(() -> {
            try {
                UsbDeviceConnection c;
                synchronized (lock) {
                    c = connection;
                }
                if (c == null) {
                    replyError(id, "NotFoundError", "Device is not open.");
                    return;
                }
                int len = length > 0 ? length : 64;
                byte[] buf = new byte[len];
                int r = c.controlTransfer(requestType(type, recipient, true), request, value, index, buf, len, TIMEOUT_MS);
                JSONObject v = new JSONObject();
                if (r < 0) {
                    v.put("data", "");
                    replyOk(id, v);
                    return;
                }
                v.put("data", Base64.encodeToString(buf, 0, r, Base64.NO_WRAP));
                replyOk(id, v);
            } catch (Throwable t) {
                replyError(id, "NetworkError", msg(t));
            }
        });
    }

    @JavascriptInterface
    public void bulkOut(final String id, final int endpointNumber, final String base64) {
        io.execute(() -> {
            try {
                UsbDeviceConnection c;
                UsbEndpoint out;
                synchronized (lock) {
                    c = connection;
                    out = epOut;
                }
                if (c == null || out == null) {
                    replyError(id, "NotFoundError", "Device is not open.");
                    return;
                }
                byte[] data = Base64.decode(base64 == null ? "" : base64, Base64.NO_WRAP);
                if (data.length == 0) {
                    JSONObject v = new JSONObject();
                    v.put("bytesWritten", 0);
                    replyOk(id, v);
                    return;
                }
                int sent = c.bulkTransfer(out, data, data.length, TIMEOUT_MS);
                if (sent < 0) {
                    replyError(id, "NetworkError", "bulkTransfer failed: the plotter did not accept data. Check the cable and that the plotter is on.");
                    return;
                }
                JSONObject v = new JSONObject();
                v.put("bytesWritten", sent);
                replyOk(id, v);
            } catch (Throwable t) {
                replyError(id, "NetworkError", msg(t));
            }
        });
    }

    @JavascriptInterface
    public void bulkIn(final String id, final int endpointNumber, final int length, final int timeoutMs) {
        io.execute(() -> {
            try {
                UsbDeviceConnection c;
                UsbEndpoint in;
                synchronized (lock) {
                    c = connection;
                    in = epIn;
                }
                if (c == null || in == null) {
                    replyError(id, "NotFoundError", "No bulk IN endpoint on this device.");
                    return;
                }
                int len = length > 0 ? length : 64;
                byte[] buf = new byte[len];
                int t = timeoutMs > 0 ? timeoutMs : TIMEOUT_MS;
                int r = c.bulkTransfer(in, buf, len, t);
                JSONObject v = new JSONObject();
                if (r < 0) {
                    v.put("data", "");
                    v.put("timeout", true);
                } else {
                    v.put("data", Base64.encodeToString(buf, 0, r, Base64.NO_WRAP));
                    v.put("timeout", false);
                }
                replyOk(id, v);
            } catch (Throwable t) {
                replyError(id, "NetworkError", msg(t));
            }
        });
    }

    @JavascriptInterface
    public void close(final String id) {
        io.execute(() -> {
            closeQuietly();
            replyOk(id, null);
        });
    }

    /* ------------------------------------------------------------ internals */

    private void doConnect(String id, int baud) {
        try {
            UsbDevice d = findDevice();
            if (d == null) {
                replyError(id, "NotFoundError",
                        "No USB serial device found. Check the OTG cable, the plotter power, and that the cable is a data cable.");
                return;
            }
            synchronized (lock) {
                device = d;
                baudRate = baud > 0 ? baud : 9600;
            }
            if (!manager.hasPermission(d)) {
                synchronized (lock) {
                    pendingConnectId = id;
                }
                final UsbDevice fd = d;
                activity.runOnUiThread(() -> {
                    try {
                        manager.requestPermission(fd, permissionIntent());
                    } catch (Throwable t) {
                        replyError(id, "NetworkError", "Could not ask for USB permission: " + msg(t));
                    }
                });
                return;
            }
            openAndInit(id, baud > 0 ? baud : 9600);
        } catch (Throwable t) {
            replyError(id, "NetworkError", msg(t));
        }
    }

    private void openAndInit(String id, int baud) {
        UsbDeviceConnection c = null;
        try {
            UsbDevice d;
            synchronized (lock) {
                d = device;
            }
            if (d == null) {
                replyError(id, "NotFoundError", "Device disappeared.");
                return;
            }
            c = manager.openDevice(d);
            if (c == null) {
                replyError(id, "NetworkError", "openDevice failed: the device is busy or was unplugged.");
                return;
            }
            UsbInterface iface = pickInterface(d);
            if (iface == null) {
                c.close();
                replyError(id, "NotFoundError", "No usable interface with bulk endpoints on this device.");
                return;
            }
            /* force = true detaches the kernel driver (ch341), which is what the browser cannot do */
            if (!c.claimInterface(iface, true)) {
                c.close();
                replyError(id, "NetworkError", "Unable to claim interface: another app may be holding it.");
                return;
            }
            UsbEndpoint out = null;
            UsbEndpoint in = null;
            for (int i = 0; i < iface.getEndpointCount(); i++) {
                UsbEndpoint ep = iface.getEndpoint(i);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_OUT && out == null) out = ep;
                if (ep.getDirection() == UsbConstants.USB_DIR_IN && in == null) in = ep;
            }
            if (out == null) {
                c.releaseInterface(iface);
                c.close();
                replyError(id, "NotFoundError", "No bulk OUT endpoint on this device.");
                return;
            }
            synchronized (lock) {
                connection = c;
                usbInterface = iface;
                epOut = out;
                epIn = in;
                connected = true;
                baudRate = baud;
            }
            applyLineCoding(c, d.getVendorId(), iface, baud);
            Log.i(TAG, "connected vid=0x" + Integer.toHexString(d.getVendorId()) + " baud=" + baud);
            replyOk(id, new JSONObject(info()));
        } catch (Throwable t) {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
            synchronized (lock) {
                connected = false;
                connection = null;
            }
            replyError(id, "NetworkError", msg(t));
        }
    }

    /** CH340 / FTDI / CP210x line coding so the plotter gets the baud rate the page uses. */
    private void applyLineCoding(UsbDeviceConnection c, int vid, UsbInterface iface, int baud) {
        try {
            if (vid == 0x1A86) {
                ctl(c, 0x40, 0xA1, 0x0000, 0x0000, null);
                int factor;
                int divisor;
                if (baud == 921600) {
                    factor = 0xF300;
                    divisor = 7;
                } else {
                    factor = 1532620800 / baud;
                    divisor = 3;
                    while ((factor > 0xfff0) && divisor > 0) {
                        factor >>= 3;
                        divisor--;
                    }
                    factor = 0x10000 - factor;
                }
                divisor |= 0x0080;
                ctl(c, 0x40, 0x9A, 0x1312, (factor & 0xff00) | divisor, null);
                ctl(c, 0x40, 0x9A, 0x0f2c, factor & 0xff, null);
                ctl(c, 0x40, 0x9A, 0x2518, 0x00C3, null); /* 8N1 */
                ctl(c, 0x40, 0xA4, 0x009F, 0x0000, null); /* DTR + RTS */
            } else if (vid == 0x0403) {
                ctl(c, 0x40, 0, 0x0000, 0x0000, null);
                int div = baud == 19200 ? 0x809C : 0x4138;
                ctl(c, 0x40, 3, div, 0x0000, null);
                ctl(c, 0x40, 4, 0x0008, 0x0000, null);
            } else if (vid == 0x10C4) {
                int ifNum = iface != null ? iface.getInterfaceNumber() : 0;
                ctl(c, 0x41, 0x00, 0x0001, ifNum, null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "line coding failed: " + t);
        }
    }

    private int ctl(UsbDeviceConnection c, int requestType, int request, int value, int index, byte[] data) {
        return c.controlTransfer(requestType, request, value, index, data, data == null ? 0 : data.length, TIMEOUT_MS);
    }

    private UsbDevice findDevice() {
        try {
            HashMap<String, UsbDevice> list = manager.getDeviceList();
            if (list == null || list.isEmpty()) return null;
            for (int vid : KNOWN_VIDS) {
                for (Map.Entry<String, UsbDevice> e : list.entrySet()) {
                    if (e.getValue().getVendorId() == vid) return e.getValue();
                }
            }
            for (Map.Entry<String, UsbDevice> e : list.entrySet()) {
                if (pickInterface(e.getValue()) != null) return e.getValue();
            }
        } catch (Throwable t) {
            Log.w(TAG, "device scan failed: " + t);
        }
        return null;
    }

    private UsbInterface pickInterface(UsbDevice d) {
        UsbInterface fallback = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface iface = d.getInterface(i);
            boolean hasOut = false;
            boolean hasIn = false;
            for (int j = 0; j < iface.getEndpointCount(); j++) {
                UsbEndpoint ep = iface.getEndpoint(j);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_OUT) hasOut = true;
                else hasIn = true;
            }
            if (hasOut) {
                if (iface.getInterfaceClass() == UsbConstants.USB_CLASS_VENDOR_SPEC) return iface;
                if (fallback == null && hasIn) fallback = iface;
                else if (fallback == null) fallback = iface;
            }
        }
        return fallback;
    }

    private void handleDetach(UsbDevice gone) {
        boolean ours;
        synchronized (lock) {
            ours = connected && (gone == null || device == null || gone.getDeviceId() == device.getDeviceId());
        }
        if (!ours) return;
        closeQuietly();
        sendToJs("window.__catrUsbEvent && window.__catrUsbEvent('disconnect','USB device unplugged')");
    }

    private void closeQuietly() {
        UsbDeviceConnection c;
        UsbInterface iface;
        synchronized (lock) {
            c = connection;
            iface = usbInterface;
            connection = null;
            usbInterface = null;
            epOut = null;
            epIn = null;
            connected = false;
        }
        if (c != null) {
            try {
                if (iface != null) c.releaseInterface(iface);
            } catch (Throwable ignored) {
            }
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private PendingIntent permissionIntent() {
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(activity.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(activity, 0, intent, flags);
    }

    private int requestType(String type, String recipient, boolean in) {
        int t = 2; /* vendor */
        if ("standard".equalsIgnoreCase(type)) t = 0;
        else if ("class".equalsIgnoreCase(type)) t = 1;
        int r = 0; /* device */
        if ("interface".equalsIgnoreCase(recipient)) r = 1;
        else if ("endpoint".equalsIgnoreCase(recipient)) r = 2;
        else if ("other".equalsIgnoreCase(recipient)) r = 3;
        return (in ? 0x80 : 0x00) | (t << 5) | r;
    }

    private static byte[] hexToBytes(String hex) {
        if (hex == null || hex.length() < 2) return null;
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private void replyOk(String id, JSONObject value) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("value", value == null ? JSONObject.NULL : value);
            sendResult(id, o.toString());
        } catch (Throwable t) {
            replyError(id, "Error", msg(t));
        }
    }

    private void replyError(String id, String name, String message) {
        if (id == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("name", name);
            o.put("message", message);
            sendResult(id, o.toString());
        } catch (Throwable ignored) {
        }
    }

    private void sendResult(String id, String json) {
        sendToJs("window.__catrUsbResult && window.__catrUsbResult(" + JSONObject.quote(id) + "," + JSONObject.quote(json) + ")");
    }

    private void sendToJs(final String js) {
        activity.runOnUiThread(() -> {
            try {
                webView.evaluateJavascript(js, null);
            } catch (Throwable t) {
                Log.w(TAG, "evaluateJavascript failed: " + t);
            }
        });
    }

    private static String msg(Throwable t) {
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
