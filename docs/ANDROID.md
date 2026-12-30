# Android service and Binder integration

For new integrations use the [AfferFree client AAR](CLIENT.md). It handles subscriptions, snapshots and motor commands with one binding. The following contracts support existing clients that use Affernet transaction numbers.

AfferFree implements these interfaces locally on `org.afferfree`. On original Bike tablets, [SensorData](EQUIPMENT.md#built-in-serial-port) supplies the internal serial readings. A separate passive binding uses the V1 action and the explicit stock Affernet component to limit repeated serial probes. AfferFree never calls that Binder or forwards commands to it.

The equipment client uses the package-scoped `org.afferfree.client.EQUIPMENT` action for USB, SensorData, [MetricsService](EQUIPMENT.md#workout-metrics-fallback) and read-only [Tread+](EQUIPMENT.md#tread-aurora) readings. `org.afferfree.client.USB` and the earlier `org.afferfree.client.IAfferFree` action have separate USB-only subscriptions and snapshots. To enforce USB-only selection across versions, use `AfferFree.usbIntent()`. Both named client helpers reject v0.2.0.

## Bind a client

Add the following to the client manifest under `<manifest>`.

```xml
<uses-permission android:name="org.afferfree.permission.BIKE" />
<queries>
    <package android:name="org.afferfree" />
</queries>
```

The permission has normal protection level. Android grants it at install time. Any installed app declaring it can access the service, including motor commands. It is not an allowlist or an interactive consent dialog.

Select an action in the following table. Each binding has its own descriptor and listener list. Discovering an exported action alone does not identify a connected machine.

| Machine | Intent action and interface descriptor | Callback descriptor |
| --- | --- | --- |
| Bike | `com.onepeloton.affernetservice.IV1Interface` | `com.onepeloton.affernetservice.IV1Callback` |
| Bike+ | `com.onepeloton.affernetservice.IBikeInterface` | `com.onepeloton.affernetservice.IBikeCallback` |
| Tread | `com.onepeloton.affernetservice.ITreadInterface` | `com.onepeloton.affernetservice.ITreadCallback` |

In a client with a `ServiceConnection` named `connection`, bind to the selected interface. For example, a Bike+ client uses

```kotlin
val descriptor = "com.onepeloton.affernetservice.IBikeInterface"
val intent = Intent(descriptor).setPackage("org.afferfree")
context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
```

Unbind when done. Read snapshots off the UI thread. The first six fields of a present snapshot give the core metrics. The power long is in hundredths of a watt.

```kotlin
data class Reading(val rpm: Long, val watts: Double, val position: Long,
                   val load: Long, val resistance: Int, val target: Int)

fun readBike(remote: IBinder): Reading? {
    val request = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
        request.writeInterfaceToken("com.onepeloton.affernetservice.IBikeInterface")
        check(remote.transact(14, request, reply, 0))
        reply.readException()
        if (reply.readInt() == 0) return null
        return Reading(reply.readLong(), reply.readLong() / 100.0,
            reply.readLong(), reply.readLong(), reply.readInt(), reply.readInt())
    } finally {
        reply.recycle()
        request.recycle()
    }
}
```

Resistance uses transaction 7. A one-way write has no reply. Read back the reported target and current resistance separately.

```kotlin
fun setResistance(remote: IBinder, value: Int) {
    require(value in 0..100)
    val request = Parcel.obtain()
    try {
        request.writeInterfaceToken("com.onepeloton.affernetservice.IBikeInterface")
        request.writeInt(value)
        check(remote.transact(7, request, null, IBinder.FLAG_ONEWAY))
    } finally {
        request.recycle()
    }
}
```

## Original Bike

The original Bike publishes `BikeData` from SensorData, MetricsService or FTDI on a callback. Subscribe using transaction 1 and unsubscribe using 2. Both accept a strong callback binder alone (2.4.444) or with the client name string (2.4.490 onward). Transaction 4 takes an interval in milliseconds and returns 0 on success. Transaction 11 takes the out-array length 31 and returns an int array of sensor calibration points over FTDI only. It reports the table as unavailable on SensorData and MetricsService.

One-way callback 1 starts with the interface token and an int presence flag. The next four longs and two ints follow the same order as the Bike+ snapshot above. The V1 stepper and load-cell slots are zero. The ADC appears later in the [V1 parcel](../app/src/main/java/org/afferfree/V1Parcel.java). Callback 2 reports a long error, including 100 on timeout.

## Tread

Register with transaction 48, passing the strong callback binder, a nullable string and the client's own package name. Unregister with 49, passing the binder and the package name. Transaction 47 sets the report interval in milliseconds. Death of a registered listener removes its callback. Transaction 83 accepts the client death token for compatibility.

| Transaction | Operation |
| --- | --- |
| 1–16 | Packet timestamp, controller versions, identifiers, state, error and calibration data, time, speed unit, gear ratio, speed and incline limits, zero-incline ADC |
| 17–20 | Current speed, current incline, target speed, target incline in tenths |
| 21–24 | Person present, detection enabled, total miles, passthrough timeout |
| 25–40 | Smartcard metadata, state, errors, safety key (31), action button, LEDs, safety line, buttons and encoders |
| 41, 42, 44 | Sleep indication and compatibility values for the aggregate error and state getters |
| 45, 46 | Set speed in tenths of mph or incline in tenths of a percent. Both accept the one-way form |
| 61–64 | Motor rpm, speed and incline motor serials and board ID |
| 82, 88 | Tread control flags and direct controller feature test |

One-way callback 1 carries an int presence flag and [TreadData](../app/src/main/java/org/afferfree/TreadParcel.java). Fields 1–40 match the getter numbers. Fields 65 and 67 carry the lock state and control flags. The service writes 79 fields. Fields 75–76 default to zero on Prism. Fields 77–79 report ADC calibration on supported L/B controllers. It reports a conservative locked value in this legacy interface when the controller cannot establish the lock state. The unified API omits the unknown field.

Callback 2 reports errors including 22 on timeout. Lock state comes from the controller report. The service does not read or change PINs. [Command checks](EQUIPMENT.md#tread) apply to both Binder APIs. A one-way call cannot return a rejection to its caller. Prefer the synchronous client AAR when the caller needs immediate error feedback.

## Bike+ and FlatIron

The original Bike, Titan and FlatIron all use the 65-field BikeData layout, including a 15-int error map at field 26, the five-int extension at 62, and empty power-meter firmware, serial and reset metadata at 63–65. Unavailable fields carry neutral values. FlatIron supports the nullable transaction 14 snapshot and callback data only. Raw power is in hundredths of a watt. Use the client API for brake position and system state.

The following command and diagnostic transactions apply to Titan.

The target is the 2.4.490 Bike+ API. The service returns a nullable snapshot and expires readings after 500 ms without an update. Individual metric getters throw when offline. The raw 256-byte packet, frame time, error history, load-cell fields and extension data follow the six core fields in [BikeParcel](../app/src/main/java/org/afferfree/BikeParcel.java). Hardware version, legacy ADC and V3 extensions have no corresponding Titan reading and use empty, zero and null respectively.

| Transaction | Operation |
| --- | --- |
| 1–6 | RPM, raw power, stepper position, load, resistance, target |
| 7 | Set resistance, one-way or synchronous |
| 8–13 | Firmware, packet bytes, packet time, motor start and end, calibration |
| 14 | Nullable BikeData snapshot |
| 15, 16 | Register or remove a callback using a strong binder followed by a client name string |
| 19 | Direct motor position is unsupported. The transaction fails without a write. |
| 21, 41 | Calibration, homing |
| 23–27 | Sleep indication, latest error code, reset local error, sensor state, global report interval in ms |
| 29–34 | Encoder, system state, error index, code, time and error array |
| 35–39 | P, Q, frame and load-cell serials, load offset |
| 42, 47, 49 | Request diagnostics, main-board serial or controller log via callbacks |
| 50–52 | Stall threshold, power target (15–800 W), disable power auto-follow |
| 53–56 | Ramp up (5–100), ramp down (5–10), maximum resistance, minimum RPM |
| 57–61 | Immersive resistance, baseline, clear firmware errors, set error, test feature bit 0–4 |

Callback descriptor `com.onepeloton.affernetservice.IBikeCallback` uses one-way transactions. Code 1 carries the same presence word and BikeData body as a snapshot. Code 2 carries a long error code, including 15 on connection loss. Code 3 reports estimated calibration progress, success as an int and a long error code. Codes 5 and 7 carry a presence word, size and byte array. Code 6 carries a serial string.

The compatibility API omits simulated modes, destructive provisioning, firmware updates, bootloader transitions or OTA callbacks. The sensor state, sleep indicator, calibration progress and error handling are approximations derived from controller status. Unknown transactions return false. Clients that depend on other interfaces, a signature check, or a fixed package need changes.

## Startup

The non-exported receiver handles locked boot, completed boot and package replacement. Repeated starts reuse the polling loop. The internal Bike and stock Tread+ readers wait for user unlock. Android 14 and newer use the special-use foreground service type while waiting for equipment or reading SensorData, MetricsService or Tread+. A live USB connection switches to connected-device mode. No network permission is needed. See [Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types) and [background start conditions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).

The service asks for USB access after the user unlocks the host. If permission is denied, reconnect the controller and grant access. Local USB policy, competing owners and OEM boot restrictions can prevent operation. The service starts independently of the USB grant.

## Verification

Run these on a dedicated emulator after building the debug app, app tests and client tests. Replace `emulator-5554` with its actual identifier.

```powershell
$serial = "emulator-5554"
adb -s $serial install -r app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s $serial install -r -t client/build/outputs/apk/androidTest/debug/client-debug-androidTest.apk
adb -s $serial shell am instrument -w -e ipc true org.afferfree.test/androidx.test.runner.AndroidJUnitRunner
adb -s $serial shell am start -W -n org.afferfree/.Dashboard
adb -s $serial shell input keyevent KEYCODE_BACK
adb -s $serial shell dumpsys activity services org.afferfree
adb -s $serial reboot
adb -s $serial wait-for-device
adb -s $serial shell getprop sys.boot_completed
adb -s $serial shell dumpsys activity services org.afferfree
```

Wait for the boot property to reach 1 before checking the service. An Android 16 emulator showed a single BikeService with `isForeground=true`, `startRequested=true` and start reason `LOCKED_BOOT_COMPLETED`. The dashboard was closed before reboot.

The cross-app test binds to the real exported service from a separate process and UID on an emulator with no controller attached. It verifies the USB connection error. It then uses simulated controllers to verify subscriptions and commands. `AuroraReaderTest` checks sustained callbacks, clock progression, invalid samples and teardown. `AuroraTest` verifies that Tread+ readings reach only equipment clients. `TreadMetricsTest` checks complete pairs, units and expiry. `AuroraGuardTest` uses an in-process test double to check unlock and key evidence, loss of safety inputs, readback, consent expiry and rejection. `DirectUsbTest` checks incoming Binder compatibility, service metadata and offline command rejection. `SensorDataTest` exercises Messenger requests, malformed and late replies, timeouts and service loss. `MetricsLinkTest` covers the read-only callback protocol, invalid samples, loss of readings and listener cleanup. `PassiveBikeBindingTest` checks the stock component, dropped readings, release order and denied access with a fake Android context. These tests send no motor commands to equipment.

### Original Bike hardware check

On an idle original Bike with the serial port available, install the matching service APK and the separate client test APK. Run this bounded check with the tablet's ADB identifier. The check subscribes through both actions, validates the readings and snapshots between callbacks, and verifies that USB-only clients receive no SensorData. After repeated serial failures, the service tries MetricsService before asking Android to stop Affernet. The check issues no motor commands.

```powershell
adb -s DEVICE shell am instrument -w -e class org.afferfree.client.test.OriginalBikeLiveTest -e liveOriginalBike true org.afferfree.client.test/androidx.test.runner.AndroidJUnitRunner
```

The default check targets SensorData. To verify an original Bike already showing **MetricsService**, add `-e expectedSource metrics_service` before the instrumentation runner. This checks the slower update interval and verifies that the samples have no ADC field. The option only selects the expected result. It leaves service discovery unchanged.

Check for a `telemetry` line and `OK (1 test)`. Remove the test client with `adb -s DEVICE uninstall org.afferfree.client.test` when finished.
