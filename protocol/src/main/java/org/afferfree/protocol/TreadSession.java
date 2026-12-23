package org.afferfree.protocol;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Serialized Prism transactions. A failed request invalidates this connection. */
public final class TreadSession implements AutoCloseable {
    private final Transport port;
    private final LongSupplier now;
    private final boolean variant;
    private Prism platform;
    private TreadStatus last;
    private long received;
    private boolean waitingForStop;
    private boolean closed;

    public TreadSession(Transport port) { this(port, System::nanoTime, false); }

    /** The L/B controllers first appear with the 3.x layout. Leave their motor interface disabled. */
    public TreadSession(Transport port, int product) {
        this(port, System::nanoTime, product == Prism.PRODUCT_L || product == Prism.PRODUCT_B);
        if (product != Prism.PRODUCT && !variant) throw new IllegalArgumentException("Unknown Prism product");
    }

    TreadSession(Transport port, LongSupplier now) {
        this(port, now, false);
    }

    private TreadSession(Transport port, LongSupplier now, boolean variant) {
        this.port = port;
        this.now = now;
        this.variant = variant;
    }

    public boolean isVariant() { return variant; }

    public synchronized Prism connect() throws IOException {
        if (closed) throw new IOException("Port closed");
        platform = null;
        last = null;
        try {
            platform = new Prism(Exchange.request(port, Prism.identify(), Prism.SIZE,
                    Prism.TIMEOUT_MS, now));
            return platform;
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    public synchronized TreadStatus poll() throws IOException {
        if (platform == null || closed) throw new IOException("No identified Prism controller");
        try {
            byte[] reply = Exchange.request(port, Prism.poll(), platform.statusSize, Prism.TIMEOUT_MS, now);
            last = new TreadStatus(reply, platform, variant);
            received = now.getAsLong();
            if (last.sleepLock() >= 0 && last.health == 0 && last.speed == 0 && last.targetSpeed == 0) {
                waitingForStop = false;
            }
            return last;
        } catch (IOException | IllegalArgumentException e) {
            platform = null;
            last = null;
            throw new IOException(e.getMessage(), e);
        }
    }

    /** Transmit once. A stop does not require proof of unlock. Never initiate a belt start. */
    public synchronized void adjust(Prism.Control command, int tenths) throws IOException {
        if (variant) throw new IllegalStateException("Prism L/B telemetry only");
        if (platform == null || closed) throw new IOException("No identified Prism controller");
        command.validate(tenths);
        if (command.isStop(tenths)) {
            // A command acknowledgement can precede physical deceleration.
            waitingForStop = true;
        } else {
            if (command == Prism.Control.SPEED && waitingForStop) {
                throw new IllegalStateException("Waiting for the Tread to confirm a stop");
            }
            long age = now.getAsLong() - received;
            if (last == null || age < 0 || age > TimeUnit.MILLISECONDS.toNanos(500)) {
                throw new IllegalStateException("Waiting for fresh Tread data");
            }
            if (last.sleepLock() < 0) {
                throw new IllegalStateException("Controller cannot confirm Tread Lock");
            }
            if (last.health != 0) throw new IllegalStateException("Check Tread controller health");
            command.checkState(tenths, last.sleepLock(), last.key, last.state, last.scState,
                    last.personDetection(), last.person, last.speed, last.targetSpeed,
                    command == Prism.Control.SPEED ? last.maxSpeed : last.maxIncline);
        }
        last = null;
        try {
            byte[] reply = Exchange.request(port, command.encode(tenths), 84, Prism.TIMEOUT_MS, now);
            command.checkReply(reply, platform.supports(Prism.VALID_FOOTERS));
        } catch (IOException | IllegalArgumentException e) {
            platform = null;
            throw new IOException(e.getMessage(), e);
        }
    }

    @Override public synchronized void close() throws IOException {
        platform = null;
        last = null;
        if (!closed) {
            closed = true;
            port.close();
        }
    }
}
