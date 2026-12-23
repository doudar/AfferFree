package org.afferfree;

import android.os.Parcel;

import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.V1Status;

/** BikeData fields for read-only bikes, with neutral values for Bike+ extensions. */
final class V1Parcel {
    private final V1Status status;
    private final String time = Long.toString(System.currentTimeMillis());

    V1Parcel(V1Status status) { this.status = status; }

    void write(Parcel p) {
        write(p, status.rpm, status.powerRaw, status.resistance, status.firmware, status.bytes(),
                time, 0, 0, "V1", status.adc);
    }

    static void writeFlatiron(Parcel p, FlatironSession.Status status) {
        write(p, status.rpm, status.watts * 100L, status.resistance, "", status.bytes(),
                Long.toString(System.currentTimeMillis()), status.systemState, status.brakePosition, "FlatIron", 0);
    }

    private static void write(Parcel p, int rpm, long powerRaw, int resistance, String firmware, byte[] packet,
                              String time, int system, int brake, String hardware, int adc) {
        p.writeInt(1);
        p.writeLong(rpm);
        p.writeLong(powerRaw);
        p.writeLong(0);
        p.writeLong(0);
        p.writeInt(resistance);
        p.writeInt(resistance);
        p.writeString(firmware);
        p.writeByteArray(packet);
        p.writeString(time);
        p.writeInt(0);
        p.writeInt(0);
        p.writeInt(0); // calibration
        p.writeInt(0);
        p.writeInt(system);
        p.writeInt(0);
        for (int i = 0; i < 5; i++) {
            p.writeInt(0);
            p.writeString("");
        }
        // The five error history pairs above are separate from the 15-entry error map.
        p.writeIntArray(new int[15]);
        p.writeString("");
        p.writeInt(0);
        p.writeString("");
        p.writeString("");
        p.writeString(""); // frame serial
        p.writeString("");
        p.writeFloat(0);
        p.writeInt(0);
        p.writeString("");
        p.writeString("");
        for (int i = 0; i < 3; i++) p.writeInt(0);
        p.writeFloat(0);
        p.writeInt(brake);
        p.writeInt(0);
        p.writeFloat(resistance);
        p.writeString("");
        p.writeInt(0);
        p.writeInt(0);
        p.writeString(hardware);
        p.writeInt(adc);
        p.writeInt(0);
        p.writeInt(0);
        p.writeFloat(0);
        for (int i = 0; i < 5; i++) p.writeInt(0);
        p.writeParcelable(null, 0);
        p.writeInt(1); // sensor power
        p.writeInt(0);
        p.writeInt(0);
        p.writeInt(0);
        p.writeIntArray(new int[5]);
        BikeParcel.writePowerMeterDefaults(p);
    }
}
