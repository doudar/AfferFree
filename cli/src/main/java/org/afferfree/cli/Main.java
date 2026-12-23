package org.afferfree.cli;

import org.afferfree.protocol.BikeSession;
import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.Diagnostics;
import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.StatusStream;
import org.afferfree.protocol.Titan;
import org.afferfree.protocol.TreadSession;
import org.afferfree.protocol.TreadStatus;
import org.afferfree.protocol.V1;
import org.afferfree.protocol.V1Session;
import org.afferfree.protocol.V1Status;
import org.afferfree.protocol.V1Stream;
import org.afferfree.cli.SerialPortTransport.Family;

import java.math.BigDecimal;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Locale;

public final class Main {
    private static final HexFormat HEX = HexFormat.ofDelimiter(" ").withUpperCase();

    public static void main(String[] args) {
        try {
            run(args);
        } catch (IOException | IllegalArgumentException | IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void run(String[] args) throws IOException, InterruptedException {
        if (args.length == 0 || args[0].equals("help")) {
            System.out.println("""
                    afferfree list
                    afferfree monitor [bike|plus|flatiron|tread] PORT [NEW_CAPTURE.bin]
                    afferfree send PORT COMMAND [VALUE]
                    afferfree encode COMMAND [VALUE]
                    afferfree inspect PORT board|diagnostics|log|head
                    afferfree replay CAPTURE.bin [v2|bike|flatiron|tread|tread206|tread256]
                    Use auto for a single Bike+, FlatIron or Tread. Specify bike for an original Bike adapter.
                    Tread commands: speed MPH, incline PERCENT, stop-belt
                    Bike+ commands:""");
            for (Control c : Control.values()) {
                if (c == Control.POSITION) continue;
                System.out.println("  " + c.name().toLowerCase(Locale.ROOT).replace('_', '-')
                        + (c.takesValue() ? " " + c.min + ".." + c.max : ""));
            }
            return;
        }
        switch (args[0]) {
            case "list" -> {
                check(args.length == 1);
                SerialPortTransport.detected().forEach(p -> System.out.println(p.getSystemPortPath()
                        + "  " + (SerialPortTransport.model(p) == Family.BIKE ? "FTDI (possible Bike)"
                        : SerialPortTransport.model(p))));
            }
            case "replay" -> {
                check(args.length == 2 || args.length == 3);
                String format = args.length == 2 ? "plus" : args[2];
                try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
                    switch (format) {
                        case "v2", "plus" -> replay(in, format.equals("v2"));
                        case "bike" -> replayBike(in);
                        case "flatiron" -> {
                            byte[] frame;
                            while ((frame = in.readNBytes(FlatironSession.RESPONSE)).length > 0) {
                                print(FlatironSession.replay(frame));
                            }
                        }
                        case "tread", "tread206", "tread256" -> replayTread(in, format);
                        default -> check(false);
                    }
                }
            }
            case "monitor" -> {
                check(args.length >= 2);
                Family family = switch (args[1]) {
                    case "bike" -> Family.BIKE;
                    case "flatiron" -> Family.FLATIRON;
                    case "plus" -> Family.PLUS;
                    case "tread" -> Family.TREAD;
                    default -> null;
                };
                int i = family == null ? 1 : 2;
                check(args.length == i + 1 || args.length == i + 2);
                try (OutputStream out = args.length == i + 1 ? OutputStream.nullOutputStream()
                        : Files.newOutputStream(Path.of(args[i + 1]), StandardOpenOption.CREATE_NEW)) {
                    monitor(args[i], family, out);
                }
            }
            case "send", "encode" -> {
                boolean live = args[0].equals("send");
                int i = live ? 2 : 1;
                check(args.length == i + 1 || args.length == i + 2);
                if (args[i].equals("speed") || args[i].equals("incline") || args[i].equals("stop-belt")) {
                    treadCommand(args, i, live);
                    return;
                }
                Control c = Control.valueOf(args[i].toUpperCase(Locale.ROOT).replace('-', '_'));
                Integer value = args.length == i + 2 ? Integer.valueOf(args[i + 1]) : null;
                byte[] bytes = c.encode(value);
                if (!live) {
                    System.out.println(HEX.formatHex(bytes));
                    return;
                }
                try (BikeSession session = open(args[1])) {
                    session.send(c, value);
                    if (c.powerControl()) {
                        System.err.println("Controller confirmed " + c);
                        BikeStatus verified = session.snapshot();
                        if (verified != null) print(verified);
                        return;
                    }
                    System.err.println("Wrote " + c + " once. No acknowledgement expected.");
                    if (c != Control.SLEEP) {
                        Thread.sleep(Titan.INTERVAL_MS);
                        print(session.poll());
                    }
                }
            }
            case "inspect" -> {
                check(args.length == 3);
                try (BikeSession session = open(args[1])) {
                    inspect(session, args[2]);
                }
            }
            default -> check(false);
        }
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid arguments. Run afferfree help.");
    }

    private static BikeSession open(String name) throws IOException {
        BikeSession session = new BikeSession(new SerialPortTransport(name, Family.PLUS));
        try {
            Titan bike = session.connect();
            System.err.printf("Titan %d.%d, status layout %s%n", bike.major, bike.minor,
                    bike.supports(Titan.FORMAT_V2) ? "v2" : "legacy");
            return session;
        } catch (IOException | RuntimeException e) {
            session.close();
            throw e;
        }
    }

    private static void inspect(BikeSession session, String kind) throws IOException {
        switch (kind) {
            case "board" -> System.out.println(Diagnostics.boardSerial(session.query(Diagnostics.MAIN_BOARD)));
            case "head", "log" -> System.out.println(HEX.formatHex(Diagnostics.logPayload(
                    session.query(kind.equals("head") ? Diagnostics.LOG_HEAD : Diagnostics.LOG))));
            case "diagnostics" -> System.out.println(HEX.formatHex(session.diagnostics()));
            default -> check(false);
        }
    }

    private static void treadCommand(String[] args, int i, boolean live) throws IOException {
        boolean stop = args[i].equals("stop-belt");
        check(args.length == i + (stop ? 1 : 2));
        Prism.Control command = args[i].equals("incline") ? Prism.Control.INCLINE : Prism.Control.SPEED;
        int tenths;
        try {
            tenths = stop ? 0 : new BigDecimal(args[i + 1]).movePointRight(1).intValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Use tenths for Tread targets", e);
        }
        byte[] encoded = command.encode(tenths);
        if (!live) {
            System.out.println(HEX.formatHex(encoded));
            return;
        }
        SerialPortTransport port = new SerialPortTransport(args[1], Family.TREAD);
        try (TreadSession session = new TreadSession(port, port.prismProduct())) {
            session.connect();
            if (!command.isStop(tenths)) session.poll();
            session.adjust(command, tenths);
            System.err.println("Received Prism reply for " + command + ". Check the reported target.");
            print(session.poll());
        } catch (IllegalStateException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    @FunctionalInterface
    private interface Reader { byte[] poll() throws IOException; }

    private static Reader reader(SerialPortTransport port) throws IOException {
        return switch (port.family) {
            case BIKE -> {
                V1Session session = new V1Session(port);
                yield () -> {
                    V1Status s = session.poll();
                    print(s);
                    return s.bytes();
                };
            }
            case FLATIRON -> {
                FlatironSession session = new FlatironSession(port);
                yield () -> {
                    FlatironSession.Status s = session.poll();
                    print(s);
                    return s.bytes();
                };
            }
            case TREAD -> {
                TreadSession session = new TreadSession(port, port.prismProduct());
                Prism p = session.connect();
                String format = p.statusSize == 206 ? "tread206" : p.supports(Prism.VALID_FOOTERS)
                        ? "tread" : "tread256";
                System.err.printf("Prism %d.%d, replay format %s%n", p.major, p.minor, format);
                yield () -> {
                    TreadStatus s = session.poll();
                    print(s);
                    return s.bytes();
                };
            }
            case PLUS -> {
                BikeSession session = new BikeSession(port);
                Titan p = session.connect();
                System.err.printf("Titan %d.%d, replay format %s%n", p.major, p.minor,
                        p.supports(Titan.FORMAT_V2) ? "v2" : "plus");
                yield () -> {
                    BikeStatus s = session.poll();
                    print(s);
                    return s.bytes();
                };
            }
        };
    }

    private static void monitor(String name, Family family, OutputStream out)
            throws IOException, InterruptedException {
        while (!Thread.currentThread().isInterrupted()) {
            SerialPortTransport port;
            try {
                port = new SerialPortTransport(name, family);
            } catch (IOException e) {
                System.err.println("Offline: " + e.getMessage());
                Thread.sleep(1000);
                continue;
            }
            try (port) {
                Reader active = null;
                while (!Thread.currentThread().isInterrupted()) {
                    byte[] sample;
                    try {
                        if (active == null) active = reader(port);
                        sample = active.poll();
                    } catch (IOException e) {
                        System.err.println("Offline: " + e.getMessage());
                        break;
                    }
                    out.write(sample);
                    Thread.sleep(switch (port.family) {
                        case PLUS -> Titan.INTERVAL_MS;
                        case FLATIRON -> FlatironSession.INTERVAL_MS;
                        case BIKE -> V1.INTERVAL_MS;
                        case TREAD -> Prism.INTERVAL_MS;
                    });
                }
            }
            Thread.sleep(1000);
        }
    }

    private static void replayBike(InputStream in) throws IOException {
        V1Stream stream = new V1Stream();
        int[] frames = {0};
        byte[] chunk = new byte[4096];
        int count;
        while ((count = in.read(chunk)) >= 0) {
            stream.accept(chunk, count, sample -> {
                print(sample);
                frames[0]++;
            });
        }
        if (frames[0] == 0) throw new IOException("No complete Bike readings");
        System.err.printf("%d samples, %d bytes skipped%n", frames[0], stream.skippedBytes());
    }

    private static void replayTread(InputStream in, String format) throws IOException {
        boolean footer = format.equals("tread");
        StatusStream stream = StatusStream.tread(format.equals("tread206") ? 206 : 256, footer);
        int[] frames = {0};
        byte[] chunk = new byte[4096];
        int count;
        while ((count = in.read(chunk)) >= 0) {
            stream.accept(chunk, count, packet -> {
                print(new TreadStatus(packet, footer));
                frames[0]++;
            });
        }
        if (frames[0] == 0) throw new IOException("No complete Tread frames");
        System.err.printf("%d samples, %d bytes skipped%n", frames[0], stream.skippedBytes());
    }

    private static void print(FlatironSession.Status s) {
        System.out.printf(Locale.ROOT, "FlatIron  %3d rpm  %4d W  resistance %d  brake %d  state %d%n",
                s.rpm, s.watts, s.resistance, s.brakePosition, s.systemState);
    }

    private static void print(V1Status s) {
        System.out.printf(Locale.ROOT, "Bike  %3d rpm  %7.2f W  resistance %d  ADC %s%n",
                s.rpm, s.watts(), s.resistance, s.adc == -1 ? "-" : Integer.toString(s.adc));
    }

    private static void print(TreadStatus s) {
        System.out.printf(Locale.ROOT, "Tread  %.1f mph  %.1f%% grade  targets %.1f mph / %.1f%%  key %d  presence %d  state %d%n",
                s.speed / 10.0, s.incline / 10.0, s.targetSpeed / 10.0, s.targetIncline / 10.0,
                s.key, s.person, s.state);
    }

    static void replay(InputStream in, boolean v2) throws IOException {
        StatusStream stream = new StatusStream();
        byte[] chunk = new byte[4096];
        int count;
        int[] frames = {0};
        while ((count = in.read(chunk)) >= 0) {
            stream.accept(chunk, count, bytes -> {
                print(new BikeStatus(bytes, v2, v2));
                frames[0]++;
            });
        }
        if (frames[0] == 0) throw new IOException("No complete Titan frames");
        System.err.printf("%d samples, %d bytes skipped%n", frames[0], stream.skippedBytes());
    }

    private static void print(BikeStatus s) {
        System.out.printf(Locale.ROOT, "%s  %3d rpm  %7.2f W  resistance %d -> %d  step %d  "
                        + "power mode %d / %s W  follow resistance %s  state %d  errors %08x%n",
                s.packetTime(), s.rpm, s.watts(), s.resistance, s.target, s.position,
                s.powerMode, s.targetWatts == null ? "-" : s.targetWatts,
                s.targetWatts == null ? "-" : s.powerTargetResistance, s.system, s.errors);
    }
}
