package org.afferfree.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDateTime;

/** A single, validated controller write. Never retried on reconnect. */
public enum Control {
    RESISTANCE(0x6459, 0, 100),
    /** Kept for source compatibility. No position command can be encoded. */
    POSITION(0x5045),
    HOME(0x786d),
    CALIBRATE(0x6257),
    STALL(0x7166, 0, 255),
    POWER(0x7873, 15, 800),
    POWER_OFF(0x7772),
    RAMP_UP(0x7974, 5, 100),
    RAMP_DOWN(0x7a75, 5, 10),
    MAX_RESISTANCE(0x7b76, 30, 100),
    MIN_RPM(0x7c77, 30, 120),
    IMMERSIVE(0x7d78, 0, 1),
    BASELINE(0x7e79, 0, 100),
    CLEAR_ERRORS(0x796e),
    SET_ERROR(0x7a6f, 1, 15),
    SLEEP(0x6156),
    WAKE(0x6055),
    SYNC_TIME(0x6d62);

    public static final String POSITION_UNSUPPORTED = "Direct motor position is read-only";
    private final int pair;
    public final int min, max;

    Control(int pair) { this(pair, 0, -1); }

    Control(int pair, int min, int max) {
        this.pair = pair;
        this.min = min;
        this.max = max;
    }

    public boolean takesValue() { return max >= min; }

    public boolean powerControl() {
        return switch (this) {
            case POWER, POWER_OFF, RAMP_UP, RAMP_DOWN, MAX_RESISTANCE, MIN_RPM -> true;
            default -> false;
        };
    }

    public byte[] encode(Integer value) {
        if (this == POSITION) throw new IllegalArgumentException(POSITION_UNSUPPORTED);
        if (this == POWER && Integer.valueOf(0).equals(value)) {
            throw new IllegalArgumentException("Use power-off to stop power mode");
        }
        if (!takesValue()) {
            if (value != null) throw new IllegalArgumentException(name() + " takes no value");
            return this == SYNC_TIME ? clock(LocalDateTime.now()) : Titan.packet(pair);
        }
        if (value == null || value < min || value > max) {
            throw new IllegalArgumentException(name() + " requires " + min + ".." + max);
        }
        return switch (this) {
            case POWER -> Titan.packet(pair, value.byteValue(), (byte) (value >>> 8));
            default -> Titan.packet(pair, value.byteValue());
        };
    }

    public static byte[] clock(LocalDateTime time) {
        byte[] data = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) (time.getYear() % 100)).put((byte) time.getMonthValue())
                .put((byte) time.getDayOfMonth()).put((byte) time.getHour())
                .put((byte) time.getMinute()).put((byte) time.getSecond())
                .putShort((short) (time.getNano() / 1_000_000)).array();
        return Titan.packet(SYNC_TIME.pair, data);
    }
}
