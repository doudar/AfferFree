# Titan USB protocol

These are interoperability notes from the supplied 2.4.444 and 2.4.490 Android packages. No Bike+ traffic was captured. The examples below are generated test vectors. Offsets are zero-based decimal, and packet bytes are hexadecimal.

## Transport and startup

The newer package maps USB vendor 12670 and product 40965 to Titan application mode, or `317e:a005`. Its native serial configuration points at `/dev/ttyACM`, starting at index 0 with two candidates. The baud selector maps to 115200. The stock path opens the serial device around a transaction. AfferFree keeps the port open. The Android implementation force-claims the CDC ACM control and data interfaces, sets 115200 8N1 and DTR/RTS, then uses bulk OUT and IN.

A tester reported control interface 0 (interrupt IN `82`) and data interface 1 (bulk OUT `01`, bulk IN `81`, 64-byte packets) on a Bike+ running v0.2.0. AfferFree discovers these by interface class, transfer type and direction. It reads one bulk packet at a time and skips empty CDC packets within the original reply deadline. A [debug trace](BIKE_PLUS_USB.md) is still needed to verify setup and telemetry on that hardware.

1. Write `F5 00 26 F6`. Allow up to 500 ms for the initial 256-byte platform reply. The Android service reconnects after a failed attempt with a delay that increases from one to eight seconds. The first valid status resets the delay.
2. Require `DE AD FE ED` at offset 0 and `DE AD BE EF` at 4. Reject the alternate platform marker `F1 FF F0 F3` at offset 50.
3. Read a 16-byte identifier at 8, then big-endian firmware major/minor and bootloader major/minor shorts at 24, 26, 28 and 30. From firmware 5.5 onward, read 128 feature bits at 32. Bit 0 is the least significant bit of the first byte. Known bits are 0 log streaming, 1 power auto-follow, 2 crash logs, 3 immersive resistance, 4 status format V2, 5 homing V2 and 7 input size 64.
4. The Android service sets the controller clock, as the reference startup does. The desktop monitor skips the clock write. Neither path sends motion commands during discovery.
5. Write `F5 52 59 F6` for each status sample. Use a 100 ms response deadline and a 33 ms delay between polls. The request is four bytes. The reply is 256 bytes. Both reference versions poll and validate the same boundary markers. No additional status checksum or authentication exchange was found in this path.

Titan 5.11 identification requires a valid checksum and trailer before feature bits or hardware IDs can be used. A mismatch between a 5.11 identity and another status version closes the session. Earlier versions keep their existing identification checks.

The live session accepts only complete replies to one request at a time. Timeout, excess data or bad markers invalidate the session. Reopening requires another platform check. Raw capture replay can also recover after lost bytes or concatenated frames. A write has no positive application-level acknowledgement. It is never queued for a future connection.

## Status layout

All multi-byte status fields below are big-endian. Signed int means 32 bits. Floats use IEEE 754 binary32. Raw bytes remain available even when displayed values are clamped.

| Offset | Length | Meaning |
| --- | --- | --- |
| 0 | 4 | `DE AD BE EF` |
| 4 | 8 | Year, month, day, hour, minute, second and unsigned short subsecond |
| 12 | 4 | Two signed firmware shorts |
| 16 | 16 | Frame serial |
| 32 | 4 | RPM, signed int clamped to 0–250 |
| 36, 40 | 4 each | Current and target resistance, signed ints clamped to 0–100 |
| 44, 48 | 4 each | Signed load reading and stepper position |
| 52, 56 | 4 each | Legacy start and end positions. V2 overlay described below |
| 60, 64 | 4 each | Calibration state and encoder angle |
| 68 | 4 | Raw power clamped to 0–250000. Display watts as raw / 100 |
| 72–74 | 1 each | Load table state, system state and error index |
| 75 | 45 | Five records, each one code byte and an eight-byte timestamp |
| 120 | 4 | Error mask |
| 124 | 40 | Ten load-cell table floats |
| 164 | 1 | Table CRC field |
| 165, 181 | 16 each | Q and P serials, respectively |
| 197, 201, 205 | 4 each | Load serial, floating offset and write cycle |
| 209, 213 | 4 each | Write date and time components |
| 217, 219, 221 | 2 each | Zero, span and temperature counts |
| 223, 227, 229 | 4, 2, 4 | Resistance offset float, position offset short and legacy resistance float |
| 233, 235, 237 | 2, 2, 1 | Load version bytes, applied offset short and stall threshold |
| 238, 239 | 1 each | Load-cell supplier ID on 5.11 and log available flag in bit 0 |
| 240, 241, 243 | 1, 2, 4 | Power auto-follow mode, unsigned watts and floating-point target resistance |
| 247–251 | 1 each | Power status, ramp up, ramp down, max resistance and minimum RPM |
| 252 | 4 | `CC DD EE FF` |

The 2.4.444 decoder reads the legacy stepper bounds. The updated decoder checks format bit 4. On V2 it uses fixed bounds 0–8000, reads immersive enabled at 58 and baseline at 59, and selects error index 1. With homing bit 5 it reads health at 52. The overlay occupies the same eight bytes, so all other offsets are unchanged.

Error bits 1–14 map to firmware codes 1–14. With homing V2, bit 15 maps to 255, bits 16–18 retain their numbers, and health bit 2 adds 254. System states 4–7 flag an error. Status history slots use one-based indexes on Binder. Code 15 also represents a controller packet timeout.

The watts scale follows BikeData clients and the raw power bounds. The service passes through RPM and raw power as longs, despite their 32-bit widths on USB. Validate the scaling, target power units and direction of stepper travel on actual hardware.

## Writes

Packets have a four-byte header `F5 xx yy F6` followed by 0–60 payload bytes. The table shows the two middle bytes in transmission order. No length field or trailing padding is added. The newer Java formatter and the older native command IDs agree on the main operations.

| CLI operation | Pair | Payload |
| --- | --- | --- |
| resistance | `64 59` | One byte, 0–100 |
| home | `78 6D` | None |
| calibrate | `62 57` | None |
| stall | `71 66` | One byte |
| power | `78 73` | Two bytes **little-endian**, 15–800 W |
| power-off | `77 72` | None |
| ramp-up, ramp-down | `79 74`, `7A 75` | One byte, 5–100 up or 5–10 down |
| max-resistance | `7B 76` | One byte, 30–100 |
| min-rpm | `7C 77` | One byte, 30–120 |
| immersive, baseline | `7D 78`, `7E 79` | One byte, 0/1 or 0–100. Require feature bit 3 |
| clear-errors, set-error | `79 6E`, `7A 6F` | None or one code, 1–15. Homing V2 limits codes to 1–5 |
| sleep, wake | `61 56`, `60 55` | None. 2.4.444 sends these, 2.4.490's corresponding method is empty |
| sync-time | `6D 62` | Year modulo 100, month, day, hour, minute, second, then milliseconds as a little-endian short |

Power targets and settings require checked Titan 5.11 identification and the power-follow feature. Use `power-off` to exit the mode. A zero-watt target is invalid. The explicit stop remains available to older controllers advertising power follow. The session reads back one fresh status after each power command. A mode, setpoint or configuration mismatch reports an unconfirmed result. No command is retried. Exit active power mode before setting ordinary resistance.

### Motor position is read-only

Use resistance levels for normal control. The dashboard and CLI omit direct position commands. The legacy and client methods reject them. Reported counts are feedback and cannot be passed back as command units. Fixed display bounds do not establish usable travel.

Before enabling any direct control, verify firmware support, units, homing, direction, end stops and calibration offsets on a supervised bench. Check feedback timing, manual knob priority, conflicting control modes, stale samples, missing echoes and disconnects before considering a ride trial. Offline arithmetic alone cannot establish safe travel or watt accuracy.

## Diagnostics and service commands

| Operation | Pair | Request and reply |
| --- | --- | --- |
| Main board | `07 FC` | 37-byte reply with an ASCII `SN:` field ending in CRLF |
| Diagnostics | `70 65` | Section number 0–4. Section 0 is 12 bytes. Each later section is 256 bytes |
| Full controller log | `75 70` | 8204-byte reply with 8192 payload bytes |
| Log head | `85 70` | Request `40 00 00 00`, reply 80 bytes |
| Crash UID, part, release | `80 80`, `80 81`, `80 82` | UID and step as big-endian shorts. Reply holds the pair, 18 bytes of data and a two-byte footer |

Diagnostic section zero contains the section index, word count and their sum. The remaining sections contain the index, 62 big-endian words and the sum of the data words modulo 2³². Log frames have little-endian magic `0xC0FFEEC1`, capacity and marker `0xDEADBEEF` after the data. A head reply includes a separate actual size at offset 8.

The library also exposes [maintenance command IDs](../protocol/src/main/java/org/afferfree/protocol/Maintenance.java) for individual sensor queries, writing serials, endpoint settings and mode changes. Some are known only from constants. Callers must supply the actual payload and reply size. The reference serial setter may erase all identifiers before replacing one. AfferFree never performs this sequence automatically. Firmware transfer, DFU recovery and provisioning workflows are unverified and are not implemented by the Android service.
