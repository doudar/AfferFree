package org.afferfree;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;

/** Snapshot on dashboard entry. Only query package and USB metadata, never bind or open a port. */
final class ControllerDiagnostics {
    private ControllerDiagnostics() {}

    static String snapshot(Context context, Machine machine) {
        String api = ControllerProbe.action(machine);
        String actions = api == null ? context.getString(R.string.unavailable)
                : api.substring(api.lastIndexOf('.') + 1) + " · " + action(context, api);
        if (machine == Machine.AURORA) actions += "\nITreadInterface · " + action(context, TreadBinder.API);
        return context.getString(R.string.controller_details, BuildConfig.VERSION_NAME, Build.MODEL,
                Build.VERSION.SDK_INT, version(context, PassiveBikeBinding.PACKAGE),
                actions, version(context, MetricsLink.PACKAGE), metrics(context), usb(context));
    }

    private static String version(Context context, String pkg) {
        try {
            String name = context.getPackageManager().getPackageInfo(pkg, 0).versionName;
            if (name != null) return name;
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            // Package visibility can be restricted on the tablet.
        }
        return context.getString(R.string.not_visible);
    }

    private static String action(Context context, String action) {
        PackageManager pm = context.getPackageManager();
        try {
            // AfferFree itself also advertises ITreadInterface. Only check the stock package.
            var match = pm.resolveService(new Intent(action).setPackage(PassiveBikeBinding.PACKAGE), 0);
            if (match == null || match.serviceInfo == null
                    || !PassiveBikeBinding.PACKAGE.equals(match.serviceInfo.packageName)) {
                return context.getString(R.string.not_visible);
            }
            var info = match.serviceInfo;
            boolean allowed = info.enabled && info.exported && (info.permission == null
                    || pm.checkPermission(info.permission, context.getPackageName()) == PackageManager.PERMISSION_GRANTED);
            return context.getString(allowed ? R.string.accessible : R.string.blocked);
        } catch (SecurityException ignored) {
            return context.getString(R.string.blocked);
        }
    }

    private static String metrics(Context context) {
        try {
            return context.getString(MetricsLink.available(context) ? R.string.accessible : R.string.unavailable);
        } catch (SecurityException ignored) {
            return context.getString(R.string.blocked);
        }
    }

    private static String usb(Context context) {
        UsbManager manager = context.getSystemService(UsbManager.class);
        if (manager == null) return context.getString(R.string.unavailable);
        try {
            var devices = new ArrayList<String>();
            for (UsbDevice device : manager.getDeviceList().values()) {
                String grant = context.getString(manager.hasPermission(device) ? R.string.granted : R.string.no_grant);
                devices.add(String.format(Locale.US, "%04X:%04X %s", device.getVendorId(), device.getProductId(), grant));
            }
            Collections.sort(devices);
            return devices.isEmpty() ? context.getString(R.string.no_devices) : String.join(", ", devices);
        } catch (SecurityException ignored) {
            return context.getString(R.string.blocked);
        }
    }
}
