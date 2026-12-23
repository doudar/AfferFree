package org.afferfree.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Peloton Tread (Prism) discovery and command framing. */
public final class Prism {
    public static final int VENDOR = 0x317e, PRODUCT = 0xa004, BAUD = 115200;
    public static final int PRODUCT_L = 0xa00e, PRODUCT_B = 0xa00f;
    public static final int SIZE = 256, LEGACY_SIZE = 206, INTERVAL_MS = 50, TIMEOUT_MS = 150;
    public static final int VALID_FOOTERS = 3, SLEEP_LOCK = 7, DUAL_KNOB = 8, ADC_CALIBRATION = 9;
    public final int major, minor, statusSize;
    private final byte[] features;

    public Prism(byte[] response) {
        ByteBuffer b = ByteBuffer.wrap(response);
        if (response.length != SIZE || b.getInt(0) != 0xdeadfeed || b.getInt(4) != 0xc0ffeec0) {
            throw new IllegalArgumentException("Expected a Prism platform reply");
        }
        // Prism reverses each version pair and encodes both shorts little-endian.
        b.order(ByteOrder.LITTLE_ENDIAN);
        major = b.getShort(26) & 0xffff;
        minor = b.getShort(24) & 0xffff;
        if (major == 0 || major > 99 || minor > 999) {
            throw new IllegalArgumentException("Invalid Prism firmware version");
        }
        statusSize = major > 2 || major == 2 && minor >= 22 ? SIZE : LEGACY_SIZE;
        features = major > 2 || major == 2 && minor >= 30
                ? Arrays.copyOfRange(response, 32, 48) : new byte[16];
        if (supports(VALID_FOOTERS) && (b.order(ByteOrder.BIG_ENDIAN).getInt(252) != 0xfeeddead
                || (byte) checksum(response, 251) != response[251])) {
            throw new IllegalArgumentException("Invalid Prism platform footer");
        }
    }

    public boolean supports(int bit) {
        return bit >= 0 && bit < 128 && (features[bit / 8] & (1 << (bit % 8))) != 0;
    }

    /** The legacy dual-button interface additionally requires a matching tablet SKU. */
    public boolean supportsLegacy(int bit, boolean variant, String sku) {
        return bit >= 0 && bit <= ADC_CALIBRATION && supports(bit)
                && (bit != DUAL_KNOB || "PLTN-RTR01".equals(sku))
                && (bit != ADC_CALIBRATION || variant);
    }

    /** The original controller must identify itself consistently in two checked replies. */
    boolean checkedOriginalStatus(ByteBuffer status) {
        return supports(VALID_FOOTERS) && major == 2 && (minor == 50 || minor == 74)
                && Short.reverseBytes(status.getShort(108)) == major
                && Short.reverseBytes(status.getShort(110)) == minor;
    }

    public static byte[] identify() { return Titan.identify(); }

    /** A zero payload leaves the machine's inactivity timer alone. */
    public static byte[] poll() { return command(0xf7f602f4, 1, 0); }

    static short checksum(byte[] frame, int length) {
        int sum = 0;
        for (int i = 0; i < length; i++) sum += frame[i] & 255;
        return (short) sum;
    }

    private static byte[] command(int id, int size, int value) {
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0xc0defeed).putInt(id).putInt(size).putInt(2).put((byte) value);
        b.putShort(80, checksum(b.array(), 80));
        b.putInt(84, 0xdeadbeef);
        return b.array();
    }

    public enum Control {
        SPEED(45, 0xf70915f4), INCLINE(46, 0xf70a16f4);

        public final int transaction;
        private final int commandId;

        Control(int transaction, int commandId) {
            this.transaction = transaction;
            this.commandId = commandId;
        }

        public void validate(int tenths) {
            if (tenths < 0 || tenths > 125 || (this == INCLINE && tenths % 5 != 0)) {
                throw new IllegalArgumentException(this == INCLINE
                        ? "Incline must be 0.0 to 12.5 in 0.5% steps"
                        : "Speed must be 0.0 to 12.5 in 0.1 mph steps");
            }
        }

        public boolean isStop(int tenths) { return this == SPEED && tenths == 0; }

        /** Both transports use the same reported state and controller-specific limits. */
        public void checkState(int target, int lock, int key, int state, int scState, int detection,
                               int person, int speed, int targetSpeed, int maximum) {
            validate(target);
            if (isStop(target)) return;
            if (lock != 0 || key != 1) throw new IllegalStateException("Check Tread Lock and the safety key");
            if (state != 0 || scState != 2) throw new IllegalStateException("Tread is not ready");
            if (detection != 0 && person != 1) throw new IllegalStateException("Tread has not detected a runner");
            if (this == SPEED && (speed <= 0 || targetSpeed <= 0)) {
                throw new IllegalStateException("Start the belt on the Tread first");
            }
            if (maximum <= 0 || target > maximum) throw new IllegalArgumentException("Outside Tread limits");
        }

        /** Motor commands use the full zero-padded 64-byte data area. */
        public byte[] encode(int tenths) {
            validate(tenths);
            return command(commandId, 64, tenths);
        }

        void checkReply(byte[] response, boolean footer) {
            ByteBuffer b = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN);
            if (response.length != 84 || b.getInt(0) != 0xc0defeed || b.getInt(4) != commandId
                    || b.getInt(8) < 0 || b.getInt(8) > 64
                    || footer && (b.getInt(80) != 0xdeadbeef || b.getShort(76) != checksum(response, 76))) {
                throw new IllegalArgumentException("Invalid Prism command response");
            }
        }
    }
}
