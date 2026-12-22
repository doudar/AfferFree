package org.afferfree.protocol;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Serialized Prism transactions. A failed request invalidates this connection. */
public final class TreadSession implements AutoCloseable {
    /** Same idle timeout Peloton's stock stack uses before it engages Tread Lock. */
    public static final long LOCK_IDLE_MS = 45_000;
    private final Transport port;
    private final LongSupplier now;
    private Prism platform;
    private TreadStatus last;
    private long received;
    private long activeSent, wakeSent, lastActivity;
    private boolean legacyUnlock;
    private boolean waitingForStop;
    private boolean closed;
    /** Controller smartcard sleep/wake follows the Android display like Peloton's screen command. */
    private Boolean screenOn;
    private long screenAttempt;
    private int lastScreenSent = -1;
    /** Dim the control LEDs briefly before the screen-off sleep cuts them. */
    private static final long LED_FADE_MS = 450;
    private boolean fadeActive;
    private int ledState; // 0 = controller default, 1 = dimmed, 2 = forced off
    private long fadeStarted;
    /** Unlock is retried until the controller reports unlocked, even if the smartcard was asleep. */
    private static final long UNLOCK_RETRY_MS = 250, UNLOCK_TIMEOUT_MS = 6000;
    private boolean unlockPending;
    private long unlockStarted, unlockLastSent;

    // Tread dial state. The two encoder fields are 2-bit quadrature states (0..3): one detent is
    // a full cycle of four state transitions; positive accumulation is one turn direction.
    private static final int QUARTER_STEPS_PER_DETENT = 4;
    private static final int DIAL_DIRECTION = 1;
    private int dialSpeedStep = 1, dialInclineStep = 5;
    private int rightState = -1, leftState = -1;
    private int rightQuarter, leftQuarter;
    private int lastLeftButton = -1, lastRightButton = -1, lastActionButton = -1;
    private boolean inputsSeen;
    private int loggedLock = -1, loggedSc = -1;
    private byte[] previousPacket;
    private boolean activityPending;

    public TreadSession(Transport port) { this(port, System::nanoTime); }

    TreadSession(Transport port, LongSupplier now) {
        this.port = port;
        this.now = now;
    }

    public synchronized Prism connect() throws IOException {
        if (closed) throw new IOException("Port closed");
        platform = null;
        last = null;
        try {
            platform = new Prism(Exchange.request(port, Prism.identify(), Prism.SIZE,
                    Prism.TIMEOUT_MS, now));
            lastActivity = TimeUnit.NANOSECONDS.toMillis(now.getAsLong());
            return platform;
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    public synchronized TreadStatus poll() throws IOException {
        if (platform == null || closed) throw new IOException("No identified Prism controller");
        try {
            byte[] poll = Prism.poll(activityPending);
            activityPending = false;
            byte[] reply = Exchange.request(port, poll, platform.statusSize, Prism.TIMEOUT_MS, now);
            TreadStatus next = new TreadStatus(reply, platform.supports(Prism.VALID_FOOTERS));
            logChanges(previousPacket, reply);
            previousPacket = reply;
            last = next;
            received = now.getAsLong();
            if (last.speed == 0 && last.targetSpeed == 0) waitingForStop = false;
            return last;
        } catch (IOException | IllegalArgumentException e) {
            platform = null;
            last = null;
            throw new IOException(e.getMessage(), e);
        }
    }

    /** Diagnostics: print every status byte that changed since the previous poll. */
    private static void logChanges(byte[] before, byte[] now) {
        if (before == null || before.length != now.length) return;
        StringBuilder sb = null;
        for (int i = 0; i < now.length; i++) {
            if (before[i] == now[i]) continue;
            // The packet timestamp/counter bytes and the checksum change on every poll.
            if (i == 4 || i == 5 || i == 6 || i == 7 || i == 8 || i == 9 || i == 10 || i == 11
                    || i == 83 || i == 84 || i == 85 || i == 86 || i == 254 || i == 255) continue;
            if (sb == null) sb = new StringBuilder("AfferFreeTread: changed");
            sb.append(' ').append(i).append(':')
                    .append(String.format("%02x", before[i] & 255)).append("->")
                    .append(String.format("%02x", now[i] & 255));
        }
        if (sb != null) System.out.println(sb);
    }

    /**
     * Tell the controller whether the Android display is on, mirroring Peloton's screen
     * notification. The smartcard (and its control lights) sleep when the screen is off.
     */
    public synchronized void setScreenOn(boolean on) {
        if (screenOn != null && screenOn == on) return;
        screenOn = on;
        if (on) {
            fadeActive = false;
        } else {
            fadeActive = true;
            fadeStarted = TimeUnit.NANOSECONDS.toMillis(now.getAsLong());
        }
        System.out.println("AfferFreeTread: screen=" + (on ? "on" : "off"));
    }

    /**
     * Keep the controller awake while the display is on (same in-class request Peloton sends),
     * mirror the display state to the smartcard, finish a pending PIN unlock, and engage Tread
     * Lock after {@link #LOCK_IDLE_MS} without input.
     */
    public synchronized void maintain() {
        if (platform == null || closed) return;
        long nowMs = TimeUnit.NANOSECONDS.toMillis(now.getAsLong());
        boolean footer = platform.supports(Prism.VALID_FOOTERS);
        if (nowMs - activeSent >= 3000) {
            activeSent = nowMs;
            // Peloton's default outside a class: locked-screen sleep timeout enabled, not in class.
            control(Prism.IN_CLASS, Prism.inClass(0), footer);
        }
        if (last == null) return;
        if (last.lockState != loggedLock || last.scStateRaw != loggedSc) {
            System.out.println("AfferFreeTread: state lock=" + last.lockState
                    + " sc=0x" + Integer.toHexString(last.scStateRaw));
            loggedLock = last.lockState;
            loggedSc = last.scStateRaw;
        }
        if (screenOn != null) {
            boolean awake = last.scStateRaw != 0x88;
            if (!screenOn) {
                if (awake && fadeActive && ledState == 0) {
                    ledState = 1;
                    setLedState(0, 2, 0, 0);
                    setLedState(1, 2, 0, 0);
                    setLedState(2, 2, 0, 0);
                }
                boolean waiting = awake && fadeActive && nowMs - fadeStarted < LED_FADE_MS;
                if (!waiting) {
                    fadeActive = false;
                    if (awake && ledState == 1) {
                        ledState = 2;
                        setLedState(0, 0, 0, 0);
                        setLedState(1, 0, 0, 0);
                        setLedState(2, 0, 0, 0);
                    }
                    boolean changed = lastScreenSent != 0;
                    if ((changed || awake) && nowMs - screenAttempt >= (changed ? 0 : 1000)) {
                        screenAttempt = nowMs;
                        lastScreenSent = 0;
                        boolean sent = control(Prism.SCREEN, Prism.screen(0), footer);
                        if (changed) {
                            System.out.println("AfferFreeTread: screen 0 sent=" + sent);
                        }
                    }
                }
            } else {
                fadeActive = false;
                boolean wrong = !awake;
                boolean changed = lastScreenSent != 1;
                if ((changed || wrong) && nowMs - screenAttempt >= (changed ? 0 : 1000)) {
                    screenAttempt = nowMs;
                    lastScreenSent = 1;
                    boolean sent = control(Prism.SCREEN, Prism.screen(1), footer);
                    if (changed) System.out.println("AfferFreeTread: screen 1 sent=" + sent);
                }
                if (awake && ledState != 0) {
                    ledState = 0;
                    setLedState(0, 2, 1, 0);
                    setLedState(1, 2, 1, 0);
                    setLedState(2, 2, 1, 0);
                }
            }
        }
        if (unlockPending) {
            if (last.lockState == 0) {
                unlockPending = false;
                lastActivity = nowMs;
                System.out.println("AfferFreeTread: unlock confirmed");
            } else if (nowMs - unlockStarted >= UNLOCK_TIMEOUT_MS
                    || Boolean.FALSE.equals(screenOn)) {
                unlockPending = false;
                System.out.println("AfferFreeTread: unlock abandoned lock=" + last.lockState
                        + " sc=0x" + Integer.toHexString(last.scStateRaw));
            } else if (last.scStateRaw != 0x88 && nowMs - unlockLastSent >= UNLOCK_RETRY_MS) {
                attemptUnlock(nowMs, footer);
            }
        }
        if (last.lockState != 0) return;
        if (last.speed > 0 || last.targetSpeed > 0) lastActivity = nowMs;
        if (nowMs - lastActivity >= LOCK_IDLE_MS) {
            System.out.println("AfferFreeTread: idle " + (nowMs - lastActivity) + "ms -> lock");
            if (requestLock()) lastActivity = nowMs;
            else lastActivity = nowMs - LOCK_IDLE_MS + 2000;
        }
    }

    /** Lock command Peloton sends when its inactivity timeout engages Tread Lock. */
    public synchronized boolean requestLock() {
        if (platform == null || closed) return false;
        boolean sent = control(Prism.LOCK, Prism.lock(), platform.supports(Prism.VALID_FOOTERS));
        System.out.println("AfferFreeTread: lock request sent=" + sent);
        return sent;
    }

    /**
     * Arm an unlock after the PIN is accepted. The controller ignores unlock while its smartcard
     * is asleep, so maintain() wakes it and retries until the lock state clears or times out.
     */
    public synchronized boolean requestUnlock() {
        if (platform == null || closed) return false;
        long nowMs = TimeUnit.NANOSECONDS.toMillis(now.getAsLong());
        unlockPending = true;
        unlockStarted = nowMs;
        lastActivity = nowMs;
        activityPending = true;
        attemptUnlock(nowMs, platform.supports(Prism.VALID_FOOTERS));
        return true;
    }

    private void attemptUnlock(long nowMs, boolean footer) {
        unlockLastSent = nowMs;
        boolean sent = !legacyUnlock
                ? control(Prism.LOCK, Prism.unlock(), footer)
                : control(Prism.UNLOCK_LEGACY, Prism.unlockLegacy(), footer);
        if (!sent) {
            legacyUnlock = !legacyUnlock;
            sent = !legacyUnlock
                    ? control(Prism.LOCK, Prism.unlock(), footer)
                    : control(Prism.UNLOCK_LEGACY, Prism.unlockLegacy(), footer);
        }
        System.out.println("AfferFreeTread: unlock request sent=" + sent
                + " legacy=" + legacyUnlock
                + " lock=" + (last == null ? -1 : last.lockState)
                + " sc=0x" + (last == null ? "?" : Integer.toHexString(last.scStateRaw)));
    }

    public synchronized boolean unlockPending() { return unlockPending; }

    public synchronized void cancelUnlock() {
        if (!unlockPending) return;
        unlockPending = false;
        System.out.println("AfferFreeTread: unlock cancelled");
    }

    /** Tell the controller a user interaction happened, resetting its inactivity lock timer. */
    public synchronized void noteActivity() { activityPending = true; }

    /** Send one LED ring state request to the controller. */
    public synchronized boolean setLedState(int location, int color, int intensity, int style) {
        if (platform == null || closed) return false;
        try {
            byte[] request = Prism.led(location, color, intensity, style);
            int id = switch (location) {
                case 0 -> Prism.LED_RIGHT;
                case 1 -> Prism.LED_LEFT;
                default -> Prism.LED_CENTER;
            };
            boolean sent = control(id, request, platform.supports(Prism.VALID_FOOTERS));
            System.out.println("AfferFreeTread: led loc=" + location + " color=" + color
                    + " intensity=" + intensity + " style=" + style + " sent=" + sent);
            return sent;
        } catch (IllegalArgumentException e) {
            System.out.println("AfferFreeTread: led rejected: " + e.getMessage());
            return false;
        }
    }

    private boolean control(int id, byte[] request, boolean footer) {
        try {
            byte[] reply = Exchange.request(port, request, 84, Prism.TIMEOUT_MS, now);
            Prism.checkControlReply(id, reply, footer);
            return true;
        } catch (IOException | IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * Translate physical dial movement into speed/incline targets. Only physical local input can
     * start a stopped belt, and only with the runner detected on the belt and the safety key in.
     */
    public synchronized void handleInputs() {
        TreadStatus s = last;
        if (s == null || platform == null || closed) return;
        long nowMs = TimeUnit.NANOSECONDS.toMillis(now.getAsLong());
        int right = s.rightEncoder() & 3, left = s.leftEncoder() & 3;
        if (s.speed > 0) activityPending = true;
        if (!inputsSeen) {
            inputsSeen = true;
            rightState = right;
            leftState = left;
            lastLeftButton = s.leftButton();
            lastRightButton = s.rightButton();
            lastActionButton = s.actionButton();
            System.out.println("AfferFreeTread: inputs start R=" + right + " L=" + left
                    + " leftButton=" + lastLeftButton + " rightButton=" + lastRightButton
                    + " actionButton=" + lastActionButton);
            return;
        }
        if (s.actionButton() != lastActionButton) {
            System.out.println("AfferFreeTread: action button " + lastActionButton + "->"
                    + s.actionButton());
            lastActionButton = s.actionButton();
            lastActivity = nowMs;
            activityPending = true;
        }
        if (s.leftButton() != lastLeftButton) {
            System.out.println("AfferFreeTread: left button " + lastLeftButton + "->" + s.leftButton());
            lastLeftButton = s.leftButton();
            lastActivity = nowMs;
            activityPending = true;
            // The controller firmware performs the jump button itself; the fork only records activity.
        }
        if (s.rightButton() != lastRightButton) {
            System.out.println("AfferFreeTread: right button " + lastRightButton + "->" + s.rightButton());
            lastRightButton = s.rightButton();
            lastActivity = nowMs;
            activityPending = true;
        }
        int qr = quadrature(rightState, right);
        if (qr != 0) {
            rightState = right;
            rightQuarter += qr * DIAL_DIRECTION;
            lastActivity = nowMs;
            activityPending = true;
            System.out.println("AfferFreeTread: right encoder " + right + " q=" + rightQuarter);
        }
        int ql = quadrature(leftState, left);
        if (ql != 0) {
            leftState = left;
            leftQuarter += ql * DIAL_DIRECTION;
            lastActivity = nowMs;
            activityPending = true;
            System.out.println("AfferFreeTread: left encoder " + left + " q=" + leftQuarter);
        }
        int maxSpeed = s.maxSpeed, maxIncline = Math.floorDiv(s.maxIncline, 5) * 5;
        if (Math.abs(rightQuarter) >= QUARTER_STEPS_PER_DETENT) {
            int detents = rightQuarter / QUARTER_STEPS_PER_DETENT;
            rightQuarter -= detents * QUARTER_STEPS_PER_DETENT;
            nudge(Prism.Control.SPEED, detents * dialSpeedStep, s.targetSpeed, maxSpeed);
        }
        if (Math.abs(leftQuarter) >= QUARTER_STEPS_PER_DETENT) {
            int detents = leftQuarter / QUARTER_STEPS_PER_DETENT;
            leftQuarter -= detents * QUARTER_STEPS_PER_DETENT;
            nudge(Prism.Control.INCLINE, detents * dialInclineStep, s.targetIncline, maxIncline);
        }
    }

    private static int quadrature(int from, int to) {
        int d = (to - from) & 3;
        return d == 1 ? 1 : d == 3 ? -1 : 0;
    }

    /** Change one target by a tenths delta from physical dial/button input. */
    private void nudge(Prism.Control command, int deltaTenths, int current, int maximum) {
        if (deltaTenths == 0) return;
        int limit = maximum > 0 ? maximum : 125;
        int target = current + deltaTenths;
        if (command == Prism.Control.SPEED) target = Math.max(5, Math.min(limit, target));
        else target = Math.max(0, Math.min(limit, target));
        System.out.println("AfferFreeTread: " + command + " delta=" + deltaTenths
                + " current=" + current + " target=" + target);
        if (target == current) return;
        try {
            adjust(command, target, true);
        } catch (IOException | RuntimeException e) {
            System.out.println("AfferFreeTread: " + command + " target=" + target
                    + " rejected: " + e.getMessage());
        }
    }

    private static String hex(byte[] data, int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length && i < data.length; i++) sb.append(String.format("%02x", data[i] & 255));
        return sb.toString();
    }

    /** Software command (Binder 45/46): never starts a stopped belt. */
    public synchronized void adjust(Prism.Control command, int tenths) throws IOException {
        adjust(command, tenths, false);
    }

    private synchronized void adjust(Prism.Control command, int tenths, boolean localDial)
            throws IOException {
        if (platform == null || closed) throw new IOException("No identified Prism controller");
        command.validate(tenths);
        if (command.isStop(tenths)) {
            // A command acknowledgement can precede physical deceleration.
            waitingForStop = true;
        } else {
            if (command == Prism.Control.SPEED && waitingForStop) {
                throw new IllegalStateException("Waiting for the Tread to confirm a stop");
            }
            if (last == null || now.getAsLong() - received > TimeUnit.MILLISECONDS.toNanos(500)) {
                throw new IllegalStateException("Waiting for fresh Tread data");
            }
            if (!platform.supports(Prism.SLEEP_LOCK) || !platform.supports(Prism.VALID_FOOTERS)) {
                throw new IllegalStateException("Controller cannot confirm Tread Lock");
            }
            if (localDial) {
                // The runner is physically turning the dial: the belt may start with a runner on it.
                if (last.lockState != 0 || last.key != 1)
                    throw new IllegalStateException("Check Tread Lock and the safety key");
                if (last.state != 0 || last.scState != 2)
                    throw new IllegalStateException("Tread is not ready");
                if (command == Prism.Control.SPEED
                        && last.personDetection() != 0 && last.person != 1)
                    throw new IllegalStateException("Tread has not detected a runner");
                int maximum = command == Prism.Control.SPEED ? last.maxSpeed : last.maxIncline;
                if (maximum <= 0 || tenths > maximum)
                    throw new IllegalArgumentException("Outside Tread limits");
            } else {
                command.checkState(tenths, last.sleepLock(), last.key, last.state, last.scState,
                        last.personDetection(), last.person, last.speed, last.targetSpeed,
                        command == Prism.Control.SPEED ? last.maxSpeed : last.maxIncline);
            }
        }
        lastActivity = TimeUnit.NANOSECONDS.toMillis(now.getAsLong());
        activityPending = true;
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
