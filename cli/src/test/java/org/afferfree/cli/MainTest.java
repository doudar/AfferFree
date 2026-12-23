package org.afferfree.cli;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class MainTest {
    @Test public void replaySampleAndEncode() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream old = System.out;
        try (PrintStream capture = new PrintStream(bytes)) {
            System.setOut(capture);
            Main.run(new String[]{"replay", Path.of("..", "examples", "synthetic.bin").toString()});
            Main.run(new String[]{"encode", "power", "300"});
        } finally {
            System.setOut(old);
        }
        String report = bytes.toString();
        assertEquals(5, report.lines().count());
        assertTrue(report.contains("168.50 W  resistance 35 -> 42"));
        assertTrue(report.contains("218.25 W  resistance 42 -> 42"));
        assertTrue(report.contains("F5 78 73 F6 2C 01"));
    }

    @Test public void rejectBadInputBeforeOpeningPort() {
        assertThrows(IllegalArgumentException.class,
                () -> Main.run(new String[]{"send", "auto", "position", "100"}));
        assertThrows(IllegalArgumentException.class,
                () -> Main.run(new String[]{"encode", "position", "0"}));
        assertThrows(IllegalArgumentException.class,
                () -> Main.run(new String[]{"send", "auto", "power", "0"}));
        assertThrows(IllegalArgumentException.class,
                () -> Main.run(new String[]{"send", "auto", "ramp-down", "11"}));
        assertThrows(IOException.class, () -> Main.replay(new ByteArrayInputStream(new byte[255]), false));
        assertThrows(IllegalArgumentException.class,
                () -> Main.run(new String[]{"send", "auto", "resistance", "101"}));
        assertThrows(IllegalArgumentException.class,
                () -> Main.run(new String[]{"send", "auto", "home", "2"}));
    }

    @Test public void bikeAndTreadCapturesAndTargets() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream old = System.out;
        try (PrintStream capture = new PrintStream(bytes)) {
            System.setOut(capture);
            Main.run(new String[]{"replay", "../examples/bike.bin", "bike"});
            Main.run(new String[]{"replay", "../examples/tread.bin", "tread"});
            Main.run(new String[]{"encode", "incline", "3.5"});
            Main.run(new String[]{"encode", "speed", "6.5"});
            Main.run(new String[]{"encode", "stop-belt"});
        } finally {
            System.setOut(old);
        }
        String report = bytes.toString();
        assertEquals(11, report.lines().count());
        assertTrue(report.contains("219.50 W  resistance 44  ADC 675"));
        assertTrue(report.contains("6.5 mph  3.0% grade  targets 7.0 mph / 3.5%"));
        assertTrue(report.contains("F4 16 0A F7 40 00 00 00 02 00 00 00 23"));
        assertTrue(report.contains("F4 15 09 F7 40 00 00 00 02 00 00 00 41"));
        assertTrue(report.contains("F4 15 09 F7 40 00 00 00 02 00 00 00 00"));
    }

    @Test public void rejectsWrongFamilyAndOffStepTargets() {
        assertEquals(SerialPortTransport.Family.BIKE, SerialPortTransport.model(0x0403, 0x6015));
        assertEquals(SerialPortTransport.Family.TREAD, SerialPortTransport.model(0x317e, 0xa004));
        assertEquals(SerialPortTransport.Family.PLUS, SerialPortTransport.model(0x317e, 0xa005));
        assertEquals(SerialPortTransport.Family.TREAD, SerialPortTransport.model(0x317e, 0xa00e));
        assertEquals(SerialPortTransport.Family.TREAD, SerialPortTransport.model(0x317e, 0xa00f));
        assertEquals(SerialPortTransport.Family.FLATIRON, SerialPortTransport.model(0x317e, 0xa00b));
        for (int id : new int[]{0xa006, 0xa007, 0xa008, 0xa00c, 0xa00d}) {
            assertNull(SerialPortTransport.model(0x317e, id));
        }
        assertThrows(IOException.class, () -> Main.run(new String[]{"replay", "../examples/bike.bin", "tread"}));
        assertThrows(IllegalArgumentException.class, () -> Main.run(new String[]{"send", "auto", "incline", "0.6"}));
        assertThrows(IllegalArgumentException.class, () -> Main.run(new String[]{"send", "auto", "speed", "2.91"}));
        assertThrows(IllegalArgumentException.class, () -> Main.run(new String[]{"send", "auto", "stop-belt", "1"}));
    }
}
