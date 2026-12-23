package org.afferfree.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Direct Prism status report. Speed and grade are in tenths, as on ITreadInterface. */
public final class TreadStatus {
    public static final int HEADER = 0xc0eeffc0;
    private final byte[] packet;
    private final ByteBuffer data;
    public final int speed, incline, targetSpeed, targetIncline, maxSpeed, maxIncline;
    public final int state, scState, key, person, rpm, controls, health;
    /** Original Prism diagnostics. A negative counter indicates an unconfirmed layout. */
    public final int eventCount, logFlags, watchdogMaxIdle, watchdogResets;
    public final int adcLow, adcHigh;
    public final boolean adcCalibrated;
    private final boolean modern;
    public final boolean hasHealth;
    private final int lock;
    public final String firmware, scFirmware;

    public TreadStatus(byte[] frame, boolean requireFooter) {
        this(frame, requireFooter, false, false, false);
    }

    public TreadStatus(byte[] frame, Prism platform, boolean variant) {
        this(frame, platform.supports(Prism.VALID_FOOTERS), variant,
                platform.supports(Prism.SLEEP_LOCK), variant && platform.supports(Prism.ADC_CALIBRATION), platform);
    }

    /** The controller family selects the layout. Feature bit 7 alone cannot distinguish them. */
    public TreadStatus(byte[] frame, boolean requireFooter, boolean modern, boolean lockPresent, boolean adcPresent) {
        this(frame, requireFooter, modern, lockPresent, adcPresent, null);
    }

    private TreadStatus(byte[] frame, boolean requireFooter, boolean modern, boolean lockPresent,
                        boolean adcPresent, Prism platform) {
        if (frame.length != Prism.SIZE && frame.length != Prism.LEGACY_SIZE) {
            throw new IllegalArgumentException("Unexpected Prism packet length");
        }
        packet = frame.clone();
        this.modern = modern;
        data = ByteBuffer.wrap(packet);
        if (data.getInt(0) != HEADER) throw new IllegalArgumentException("Invalid Prism header");
        if (requireFooter && !validFooter(packet)) {
            throw new IllegalArgumentException("Invalid Prism status footer or checksum");
        }

        firmware = u8(16) + "." + u8(17) + "." + littleShort(18);
        state = switch (u8(52)) {
            case 0xaa -> 0;
            case 0x11 -> 1;
            case 0x22 -> 2;
            case 0x33 -> 3;
            case 0xbb -> 4;
            case 0xcc -> 5;
            case 0xdd -> 6;
            case 0xee -> 7;
            case 0xde -> 8;
            default -> -1;
        };
        maxSpeed = u8(89);
        maxIncline = u8(90);
        speed = u8(92);
        incline = u8(93);
        targetSpeed = u8(94);
        targetIncline = u8(95);
        person = u8(96);
        scFirmware = littleShort(108) + "." + littleShort(110);
        scState = switch (u8(128)) {
            case 0x88 -> 1;
            case 0xaa -> 2;
            case 0xdd -> 3;
            default -> 0;
        };
        key = u8(134);
        rpm = u8(153);
        controls = u8(195) & 15;
        boolean original = !modern && platform != null && platform.checkedOriginalStatus(data);
        hasHealth = modern || original;
        health = hasHealth ? Integer.reverseBytes(data.getInt(201)) : packet[201] & 127;
        lock = hasHealth && lockPresent ? packet[205] & 255 : -1;
        eventCount = original ? packet[196] & 255 : -1;
        logFlags = original ? packet[197] & 255 : -1;
        watchdogMaxIdle = original ? Short.reverseBytes(data.getShort(198)) & 0xffff : -1;
        watchdogResets = original ? packet[200] & 255 : -1;
        int adc = lockPresent ? 206 : 205;
        if (adcPresent && (!modern || packet.length < adc + 5)) {
            throw new IllegalArgumentException("Invalid Prism calibration layout");
        }
        adcLow = adcPresent ? littleShort(adc) : 0;
        adcHigh = adcPresent ? littleShort(adc + 2) : 0;
        adcCalibrated = adcPresent && u8(adc + 4) == 1;
    }

    static boolean validFooter(byte[] packet) {
        ByteBuffer b = ByteBuffer.wrap(packet);
        return packet.length == Prism.SIZE && b.getInt(250) == 0xefbeadde
                && b.getShort(254) == Prism.checksum(packet, 250);
    }

    public byte[] bytes() { return packet.clone(); }
    private int u8(int index) { return packet[index] & 255; }
    private int littleShort(int index) { return u8(index) | u8(index + 1) << 8; }
    private String serial(int offset) {
        return new String(packet, offset, 16, StandardCharsets.ISO_8859_1).trim();
    }

    public String boardHardware() {
        int word = data.getInt(12);
        return Integer.toString(modern ? Integer.reverseBytes(word) : word);
    }
    public String boardSerial() { return serial(20); }
    public String chassisSerial() { return serial(36); }
    public int[] motorErrors() {
        int[] errors = new int[4];
        int count = 0;
        for (int i = 54; i < 58; i++) {
            int e = u8(i);
            if (e >= 1 && e <= 20) errors[count++] = e + 1;
            else if (e == 21) errors[count++] = 31;
            else if (e == 22) errors[count++] = 33;
            else if (e == 34) errors[count++] = 34;
        }
        return errors;
    }
    public String errorTimes() {
        return Integer.toString(data.getInt(58)) + data.getInt(62) + data.getInt(66) + data.getInt(70);
    }
    public int calibration() { return u8(74); }
    public String calibrationData() {
        StringBuilder result = new StringBuilder();
        for (int i = 75; i < 83; i++) result.append(u8(i));
        return result.toString();
    }
    public long boardTime() { return data.getInt(83) & 0xffffffffL; }
    public int speedUnit() { return u8(87); }
    public int gearRatio() { return u8(88); }
    public int zeroInclineAdc() { return u8(91); }
    public int personDetection() { return u8(97); }
    public long totalMiles() { return data.getInt(98) & 0xffffffffL; }
    public long passthroughTimeout() { return data.getInt(102) & 0xffffffffL; }
    public String scHardware() { return u8(106) + "." + u8(107); }
    public String scSerial() { return serial(112); }
    public int[] scErrors() {
        int e = switch (u8(129)) {
            case 1 -> 1;
            case 2 -> 26;
            case 3 -> 30;
            case 4 -> 27;
            case 5 -> 28;
            case 6 -> 29;
            case 8 -> 67;
            default -> 0;
        };
        return new int[]{e};
    }
    public long scErrorTime() { return data.getInt(130) & 255; }
    public int actionButton() { return u8(135); }
    public int rightLed() { return u8(136); }
    public int leftLed() { return u8(137); }
    public int centerLed() { return u8(138); }
    public int safetyLine() { return u8(139); }
    public int leftButton() { return u8(140); }
    public int rightButton() { return u8(141); }
    public int rightEncoder() { return data.getInt(142); }
    public int leftEncoder() { return data.getInt(146); }
    public int personTimeout() { return u8(150); }
    public int classState() { return u8(151); }
    public String speedMotorSerial() { return serial(154); }
    public String inclineMotorSerial() { return serial(170); }
    public int motorId() { return u8(186); }
    public int keyDebounce() { return u8(187); }
    public int motorType() { return u8(188); }
    public int processorId() { return littleShort(189); }
    public int sleepLock() { return lock; }
    public boolean logAvailable() { return logFlags >= 0 && (logFlags & 1) != 0; }
    public boolean stopEvent() { return logFlags >= 0 && (logFlags & 2) != 0; }
}
