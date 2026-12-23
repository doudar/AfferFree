package org.afferfree;

import android.os.SystemClock;
import android.util.Log;

import org.afferfree.protocol.Titan;

import java.net.SocketTimeoutException;
import java.util.function.Consumer;

/** A debug-only log of USB operations. Never log packets, serial numbers or exception messages. */
final class UsbTrace {
    private final Consumer<String> observer;
    private String phase = "discovery";
    private String lastFailure = "";
    private int attempt, details, reads, writes, rxBytes, txBytes, empty, errors, samples;
    private boolean streaming;
    private long since = SystemClock.elapsedRealtime();

    UsbTrace() { this(null); }

    UsbTrace(Consumer<String> observer) { this.observer = observer; }

    synchronized void stage(String name) {
        if (BuildConfig.DEBUG) phase = name;
    }

    synchronized void opening(Machine machine, int vendor, int product) {
        if (!BuildConfig.DEBUG) return;
        phase = "open";
        attempt++;
        lastFailure = "";
        streaming = false;
        details = 16; // Bound first-frame detail even for a device returning repeated empty packets.
        event(machine.label + " vid=" + hex(vendor) + " pid=" + hex(product)
                + " permission=true transport=" + (machine.ftdi() ? "FTDI" : "CDC-ACM"));
    }

    synchronized void openingSensorData() {
        if (!BuildConfig.DEBUG) return;
        phase = "sensor-data-bind";
        attempt++;
        streaming = false;
        lastFailure = "";
        event("Bike transport=SensorData");
    }

    synchronized void event(String message) {
        if (!BuildConfig.DEBUG) return;
        String line = "attempt=" + attempt + " phase=" + phase + " " + message;
        if (observer == null) Log.i("AfferFreeUsb", line);
        else observer.accept(line);
    }

    synchronized void bulk(boolean input, int requested, int result, int timeoutMs, long start) {
        if (!BuildConfig.DEBUG) return;
        if (input) {
            reads++;
            rxBytes += Math.max(0, result);
            if (result == 0) empty++;
        } else {
            writes++;
            txBytes += Math.max(0, result);
        }
        boolean error = input ? result < 0 : result != requested;
        if (error) errors++;
        if (error || (!streaming && details > 0)) {
            if (details > 0) details--;
            event((input ? "bulk-IN" : "bulk-OUT") + " requested=" + requested + " rc=" + result
                    + " timeoutMs=" + timeoutMs + " elapsedMs=" + (SystemClock.elapsedRealtime() - start));
        }
    }

    synchronized void sample() {
        if (!BuildConfig.DEBUG) return;
        if (!streaming) event("first valid telemetry");
        streaming = true;
        samples++;
    }

    synchronized void failure(Exception error, int retryMs) {
        if (!BuildConfig.DEBUG) return;
        String reason = error instanceof SocketTimeoutException ? "incomplete-reply"
                : error.getCause() instanceof IllegalArgumentException ? "invalid-reply"
                : error.getClass().getSimpleName();
        if (error.getCause() instanceof Titan.InvalidReply reply) reason += " field=" + reply.field;
        lastFailure = " lastFailure=" + phase + "/" + reason;
        event("failed=" + reason + " retryMs=" + retryMs);
        phase = "retry";
    }

    // Called independently of the I/O executor, so a blocked open/read is visible too.
    synchronized void summary() {
        if (!BuildConfig.DEBUG) return;
        long now = SystemClock.elapsedRealtime();
        event("windowMs=" + (now - since) + " reads=" + reads + " rxBytes=" + rxBytes
                + " emptyReads=" + empty + " writes=" + writes + " txBytes=" + txBytes
                + " bulkErrors=" + errors + " samples=" + samples
                + (phase.equals("retry") ? lastFailure : ""));
        reads = writes = rxBytes = txBytes = empty = errors = samples = 0;
        since = now;
    }

    static String hex(int value) {
        return "0x" + Integer.toHexString(value);
    }
}
