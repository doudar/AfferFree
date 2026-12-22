package org.afferfree.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Peloton Tread (Prism) discovery and command framing. */
public final class Prism {
    public static final int VENDOR = 0x317e, PRODUCT = 0xa004, BAUD = 115200;
    public static final int SIZE = 256, LEGACY_SIZE = 206, INTERVAL_MS = 50, TIMEOUT_MS = 150;
    public static final int VALID_FOOTERS = 3, SLEEP_LOCK = 7;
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

    public static byte[] identify() { return Titan.identify(); }

    /** A zero payload leaves the machine's inactivity timer alone. */
    public static byte[] poll() { return command(0xf7f602f4, 1, 0); }

    /** Activity poll: Peloton sends value 1 for a touch event, which resets the inactivity lock timer. */
    public static byte[] poll(boolean activity) { return command(0xf7f602f4, 1, activity ? 1 : 0); }

    /** Class/session state command: 1 suppresses the Tread Lock inactivity lock (Peloton sends it in a class). */
    public static final int IN_CLASS = 0xf72733f4;
    /** Screen on/off notification: Peloton sends 1 when waking the Tread, 0 for screen off. */
    public static final int SCREEN = 0xf72834f4;
    /** Lock/unlock request: Peloton sends 1 to unlock (after PIN accepted) and 0 to lock. */
    public static final int LOCK = 0xf71824f4;
    /** Payload-less unlock variant Peloton uses when USE_ENABLE_TO_UNLOCK is off. */
    public static final int UNLOCK_LEGACY = 0xf62600f5;

    public static byte[] inClass(int value) { return command(IN_CLASS, 1, value); }
    public static byte[] screen(int value) { return command(SCREEN, 1, value); }
    public static byte[] lock() { return command(LOCK, 1, 0); }
    public static byte[] unlock() { return command(LOCK, 1, 1); }
    public static byte[] unlockLegacy() { return command(UNLOCK_LEGACY, 0, 0); }

    static void checkControlReply(int id, byte[] response, boolean footer) {
        ByteBuffer b = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN);
        if (response.length != 84 || b.getInt(0) != 0xc0defeed || b.getInt(4) != id
                || b.getInt(8) < 0 || b.getInt(8) > 64
                || footer && (b.getInt(80) != 0xdeadbeef || b.getShort(76) != checksum(response, 76))) {
            throw new IllegalArgumentException("Invalid Prism control response");
        }
    }

    static short checksum(byte[] frame, int length) {
        int sum = 0;
        for (int i = 0; i < length; i++) sum += frame[i] & 255;
        return (short) sum;
    }

    /** Per-control LED ring command IDs (0, 1, 2 = right, left, center). */
    public static final int LED_RIGHT = 0xf71d29f4, LED_LEFT = 0xf71b27f4, LED_CENTER = 0xf71c28f4;

    /** LED state request: location 0..2, colour 0..2, intensity 0..1, style 0..2. */
    public static byte[] led(int location, int color, int intensity, int style) {
        int id = switch (location) {
            case 0 -> LED_RIGHT;
            case 1 -> LED_LEFT;
            case 2 -> LED_CENTER;
            default -> throw new IllegalArgumentException("LED location must be 0 to 2");
        };
        if (color < 0 || color > 2) throw new IllegalArgumentException("LED colour must be 0 to 2");
        if (intensity < 0 || intensity > 1) throw new IllegalArgumentException("LED intensity must be 0 or 1");
        if (style < 0 || style > 2) throw new IllegalArgumentException("LED style must be 0 to 2");
        return command(id, 3, new byte[] {(byte) color, (byte) intensity, (byte) style});
    }

    static byte[] command(int id, int size, int value) {
        return command(id, size, new byte[] {(byte) value});
    }

    private static byte[] command(int id, int size, byte[] data) {
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0xc0defeed).putInt(id).putInt(size).putInt(2).put(data);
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
            // Incline is accepted without a runner (like the machine's own incline knob); enforce runner only for speed.
            if (this == SPEED && detection != 0 && person != 1) throw new IllegalStateException("Tread has not detected a runner");
            if (this == SPEED && (speed <= 0 || targetSpeed <= 0)) {
                throw new IllegalStateException("Start the belt on the Tread first");
            }
            if (maximum <= 0 || target > maximum) throw new IllegalArgumentException("Outside Tread limits");
        }

        /** Peloton's own Tread communicator sends these with a 1-byte data area (p023h1.a.d(cmd, {value}, 1)). */
        public byte[] encode(int tenths) {
            validate(tenths);
            return command(commandId, 1, tenths);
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
