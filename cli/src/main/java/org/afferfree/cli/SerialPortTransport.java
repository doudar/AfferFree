package org.afferfree.cli;

import com.fazecast.jSerialComm.SerialPort;
import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.Titan;
import org.afferfree.protocol.Transport;
import org.afferfree.protocol.V1;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

final class SerialPortTransport implements Transport {
    private final SerialPort port;
    enum Family { BIKE, PLUS, TREAD, FLATIRON }
    final Family family;

    static Family model(int vendor, int product) {
        if (vendor == Titan.VENDOR && product == Titan.PRODUCT) return Family.PLUS;
        if (vendor == Prism.VENDOR && (product == Prism.PRODUCT || product == Prism.PRODUCT_L
                || product == Prism.PRODUCT_B)) return Family.TREAD;
        if (vendor == Titan.VENDOR && product == FlatironSession.PRODUCT) return Family.FLATIRON;
        if (vendor == 0x0403 && (product == 0x6001 || product == 0x6015)) return Family.BIKE;
        return null;
    }

    static Family model(SerialPort p) { return model(p.getVendorID(), p.getProductID()); }

    static List<SerialPort> detected() {
        return Arrays.stream(SerialPort.getCommPorts())
                .filter(p -> model(p) != null)
                .toList();
    }

    int prismProduct() {
        return model(port) == Family.TREAD ? port.getProductID() : Prism.PRODUCT;
    }

    SerialPortTransport(String name, Family expected) throws IOException {
        if ("auto".equals(name)) {
            List<SerialPort> matches = detected().stream()
                    .filter(p -> expected == null ? model(p) != Family.BIKE : expected == model(p))
                    .toList();
            if (matches.size() != 1) throw new IOException("Expected one matching port, found " + matches.size());
            port = matches.get(0);
        } else {
            port = Arrays.stream(SerialPort.getCommPorts())
                    .filter(p -> name.equals(p.getSystemPortName()) || name.equals(p.getSystemPortPath()))
                    .findFirst().orElseThrow(() -> new IOException("Port not found: " + name));
        }
        Family identified = model(port);
        if (port.getVendorID() == Titan.VENDOR && identified == null) {
            throw new IOException("Unsupported controller");
        }
        if ((expected == Family.FLATIRON && identified != expected)
                || (identified != null && identified != Family.BIKE && expected != null && identified != expected)) {
            throw new IOException("Wrong controller for " + expected);
        }
        if (expected == null && identified == Family.BIKE) {
            throw new IOException("For an original Bike adapter, specify monitor bike PORT");
        }
        family = expected != null ? expected : identified != null ? identified : Family.PLUS;
        int baud = switch (family) {
            case FLATIRON -> FlatironSession.BAUD;
            case BIKE -> V1.BAUD;
            case PLUS -> Titan.BAUD;
            case TREAD -> Prism.BAUD;
        };
        port.setComPortParameters(baud, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY);
        port.setFlowControl(SerialPort.FLOW_CONTROL_DISABLED);
        if (!port.openPort()) throw new IOException("Cannot open " + port.getSystemPortPath());
        port.flushIOBuffers();
    }

    @Override public void write(byte[] request) throws IOException {
        if (port.writeBytes(request, request.length) != request.length) {
            throw new IOException("Incomplete serial write");
        }
    }

    @Override public int read(byte[] buffer, int timeoutMs) throws IOException {
        if (!port.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, timeoutMs, 0)) {
            throw new IOException("Cannot set serial timeout");
        }
        int count = port.readBytes(buffer, buffer.length);
        if (count < 0) throw new IOException("Serial read failed");
        return count;
    }

    @Override public void close() { port.closePort(); }
}
