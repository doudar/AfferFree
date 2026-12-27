package org.afferfree;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.IBinder;

import androidx.test.platform.app.InstrumentationRegistry;

import org.afferfree.client.AfferFree;
import org.afferfree.client.IAfferFree;
import org.junit.Test;

import static org.junit.Assert.*;

public class DirectUsbTest {
    @Test public void usbAttachmentSuppressesOnlyTheAutomaticVisit() {
        Intent attached = new Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        assertTrue(Dashboard.automaticAttachment(attached, null));
        Bundle state = new Bundle();
        state.putBoolean("automaticAttachment", true);
        assertTrue(Dashboard.automaticAttachment(attached, state));
        state.putBoolean("automaticAttachment", false);
        assertFalse(Dashboard.automaticAttachment(attached, state));
        assertFalse(Dashboard.automaticAttachment(attached.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY), null));
        assertFalse(Dashboard.automaticAttachment(new Intent(Intent.ACTION_MAIN), null));
    }

    @Test public void newClientsAndExistingUsbOnlyClientsKeepDistinctBindings() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Intent client = AfferFree.intent();
        assertEquals("org.afferfree", client.getPackage());
        assertEquals("org.afferfree.client.EQUIPMENT", client.getAction());
        assertEquals("org.afferfree.client.USB", AfferFree.usbIntent().getAction());
        assertEquals(client.getPackage(), AfferFree.usbIntent().getPackage());
        ResolveInfo equipment = context.getPackageManager().resolveService(client, PackageManager.GET_META_DATA);
        assertTrue(equipment.serviceInfo.metaData.getBoolean("org.afferfree.MANAGES_AFFERNET"));
        // Check manifest resolution and the local Binder descriptor separately.
        BikeService service = new BikeService();
        assertNotSame(service.onBind(client), service.onBind(AfferFree.usbIntent()));
        for (String action : new String[]{client.getAction(), AfferFree.ACTION_USB, IAfferFree.DESCRIPTOR, V1Binder.API,
                BikeBinder.API, TreadBinder.API}) {
            Intent request = new Intent(action).setPackage(client.getPackage());
            ResolveInfo resolved = context.getPackageManager().resolveService(request, 0);
            assertNotNull(action, resolved);
            assertEquals("org.afferfree", resolved.serviceInfo.packageName);
            assertEquals(BikeService.class.getName(), resolved.serviceInfo.name);
            IBinder binder = service.onBind(request);
            assertEquals(action.equals(client.getAction()) || action.equals(AfferFree.ACTION_USB)
                            ? IAfferFree.DESCRIPTOR : action,
                    binder.getInterfaceDescriptor());
        }
    }

    @Test public void offlineServiceHasNoDataAndCannotAcceptCommands() throws Exception {
        // No onCreate, no I/O loop and no access to a real controller.
        BikeService service = new BikeService();
        IAfferFree api = IAfferFree.Stub.asInterface(service.onBind(AfferFree.intent()));
        assertEquals(Machine.NONE, service.machine());
        assertNull(api.getLatest());
        assertTrue(api.getConnectionError().contains("USB"));
        assertNull(service.snapshot());
        assertNull(service.bike());
        assertNull(service.tread());
        assertThrows(IllegalStateException.class, () -> api.setResistance(20));
        assertThrows(IllegalStateException.class, () -> api.setTargetPower(100));
        assertThrows(IllegalStateException.class, api::stopTargetPower);
        assertThrows(IllegalStateException.class, () -> api.setMotorPosition(1500));
        assertThrows(IllegalStateException.class, api::homeMotor);
        assertThrows(IllegalStateException.class, api::calibrateBike);
        assertThrows(IllegalStateException.class, () -> api.setSpeed(30));
        assertThrows(IllegalStateException.class, () -> api.setIncline(15));
        assertThrows(IllegalStateException.class, api::stopBelt);
        assertNull(api.getLatest());
    }
}
