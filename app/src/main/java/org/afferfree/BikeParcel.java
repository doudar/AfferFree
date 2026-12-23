package org.afferfree;

import android.os.Parcel;

import org.afferfree.protocol.BikeStatus;

import java.util.StringJoiner;

/** Nullable BikeData through the 3.6.2 tail, keeping the older prefixes in wire order. */
final class BikeParcel {
    private BikeParcel() {}

    static void write(Parcel p, BikeStatus s) {
        p.writeInt(s == null ? 0 : 1);
        if (s == null) return;
        p.writeLong(s.rpm);
        p.writeLong(s.powerRaw);
        p.writeLong(s.position);
        p.writeLong(s.load);
        p.writeInt(s.resistance);
        p.writeInt(s.target);
        p.writeString(s.firmware);
        p.writeByteArray(s.bytes());
        p.writeString(s.packetTime());
        p.writeInt(s.start);
        p.writeInt(s.end);
        p.writeInt(s.calibration);
        p.writeInt(s.angle);
        p.writeInt(s.system);
        p.writeInt(s.errorIndex);
        for (int i = 0; i < 5; i++) {
            p.writeInt(s.errorCode(i));
            p.writeString(s.errorTime(i));
        }
        p.writeIntArray(s.errorMap());
        StringJoiner table = new StringJoiner(", ", "[ ", " ]");
        for (int i = 0; i < 10; i++) table.add(Float.toString(s.tableEntry(i)));
        p.writeString(table.toString());
        p.writeInt(s.tableCrc());
        p.writeString(s.pSerial());
        p.writeString(s.qSerial());
        p.writeString(s.frameSerial());
        p.writeString(s.loadSerial());
        p.writeFloat(s.loadOffset());
        p.writeInt(s.writeCycle());
        p.writeString(s.writeDate());
        p.writeString(s.writeTime());
        p.writeInt(s.zero());
        p.writeInt(s.span());
        p.writeInt(s.temperature());
        p.writeFloat(s.resistanceOffset());
        p.writeInt(s.positionOffset());
        p.writeInt(s.tableState());
        p.writeFloat(s.legacyResistance());
        p.writeString(s.loadVersion());
        p.writeInt(s.appliedOffset());
        p.writeInt(s.stallThreshold());
        p.writeString(""); // hardware version unavailable on Titan
        p.writeInt(0); // legacy ADC
        p.writeInt(s.powerMode);
        p.writeInt(s.setPoint);
        p.writeFloat(s.powerTargetResistance);
        p.writeInt(s.powerState);
        p.writeInt(s.rampUp);
        p.writeInt(s.rampDown);
        p.writeInt(s.maxResistance);
        p.writeInt(s.minRpm);
        p.writeParcelable(null, 0); // no V3 extension
        p.writeInt(1); // sensor power
        p.writeInt(s.immersive ? 1 : 0);
        p.writeInt(s.baseline);
        p.writeInt(s.health);
        p.writeIntArray(s.extendedErrors());
        writePowerMeterDefaults(p);
    }

    static void writePowerMeterDefaults(Parcel p) {
        p.writeString(""); // firmware
        p.writeString(""); // serial
        p.writeInt(0); // last zero reset
    }
}
