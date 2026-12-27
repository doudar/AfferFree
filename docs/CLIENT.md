# Android clients

Use the `client` Android library from a service, activity or another process. The generated [IAfferFree](../client/src/main/aidl/org/afferfree/client/IAfferFree.aidl) contract carries both live readings and motor requests. The client runs on Android 8 or later without a vendor library or direct hardware access.

**Use the matching APK and AAR from 0.3.0 or later** to receive readings from the original Bike's built-in serial port. Both bindings below target `org.afferfree`. Neither action exists on the old 0.2.0 service that could use Affernet. If `bindService` returns false, report that the requested AfferFree service is unavailable. Do not retry with another action or package.

| Intent | Action | Readings |
| --- | --- | --- |
| `AfferFree.intent()` | `org.afferfree.client.EQUIPMENT` | USB, original Bike SensorData, Bike or Tread+ MetricsService, or Tread+ telemetry from Affernet or the G700 USB reader |
| `AfferFree.usbIntent()` | `org.afferfree.client.USB` | Direct USB only, compatible with 0.2.1 |

Apps already compiled against 0.2.1 keep their USB-only binding. To use SensorData, rebuild with the newer AAR and use `AfferFree.intent()`. If your app requires direct USB, use `usbIntent()` when updating the library.

## Add the library

Build with `./gradlew :client:assembleRelease`, or download the client AAR. Copy it to `app/libs/afferfree-client.aar` in your project. In the consuming module's Gradle dependencies, add

```kotlin
implementation(files("libs/afferfree-client.aar"))
```

The merged manifest requests `org.afferfree.permission.BIKE` and declares package visibility for `org.afferfree`. This normal permission gives every declaring app access to readings **and motor commands**. Install client apps you trust.

## Optional Grupetto fallback

Clients that can use [Grupetto](https://github.com/doudar/grupetto)'s active equipment session can opt into `GrupettoFallback`. Use a build of the client AAR containing this helper. The existing `AfferFree.intent()` and `usbIntent()` keep their standalone package and behavior.

Add the following under the client app's `<manifest>` element. Merge the package entry into any existing `<queries>` block.

```xml
<uses-permission android:name="com.spop.poverlay.permission.AFFERFREE" />
<queries>
    <package android:name="com.spop.poverlay" />
</queries>
```

Choose a provider before binding. In the service example below, replace the body of `bind()` with the following code.

```kotlin
if (bound) return true
val intent = org.afferfree.client.GrupettoFallback.findEquipment(context) ?: return false
bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE)
return bound
```

Discovery prefers standalone equipment, then standalone USB for 0.2.1, then Grupetto. Use `findUsb(context)` to accept only direct USB data. Both lookups return null when no suitable service resolves or the preferred provider's read permission is missing. An installed standalone service retains priority even if its current reading is missing. If packages change, unbind and run discovery again, including after `onNullBinding` or `onBindingDied`. Clear cached measurements and avoid replaying commands.

**Install the provider before the client when possible.** On Android 16, installing a provider later can leave its normal permission ungranted. Updating or reinstalling the client in place after the provider is installed restores access. Handle `SecurityException` from `bindService` if the permission changes after discovery.

Check `name.packageName == GrupettoFallback.PACKAGE` in `onServiceConnected` to identify this provider. Grupetto can report an additional `SOURCE` value of `GrupettoFallback.NATIVE` for its native equipment stream. `AfferFree.isFresh` applies a 500 ms limit to it. Read optional fields only when present.

Grupetto shares metrics and accepts only Bike+ `setResistance` requests. Apps that need that control must declare `com.spop.poverlay.permission.CONTROL_BIKE_RESISTANCE`, request it at runtime with `GrupettoFallback.RESISTANCE_PERMISSION`, and stay subscribed while controlling resistance. Handle permission denial, stale data and existing control sessions. Other commands throw `UnsupportedOperationException`.

## Bind from a service

The example uses a single worker for Binder requests. Create the connection in your service's `onCreate`, call `bind` once and call `close` in `onDestroy`. The reading callback runs on Binder threads. Hand off slow work to your own processing queue.

```kotlin
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import org.afferfree.client.AfferFree
import org.afferfree.client.IAfferFree
import org.afferfree.client.IMetricsListener
import java.util.concurrent.Executors

class Equipment(
    private val context: Context,
    private val receive: (Bundle?) -> Unit,
    private val failure: (Exception) -> Unit
) : ServiceConnection, AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var remote: IAfferFree? = null
    private var bound = false

    private val listener = object : IMetricsListener.Stub() {
        override fun onMetrics(sample: Bundle) {
            if (AfferFree.isFresh(sample)) receive(sample)
        }
        override fun onDisconnected() = receive(null)
    }

    fun bind(): Boolean {
        if (!bound) bound = context.bindService(AfferFree.intent(), this, Context.BIND_AUTO_CREATE)
        return bound
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val api = IAfferFree.Stub.asInterface(binder)
        remote = api
        worker.execute {
            try {
                if (remote === api) {
                    api.subscribe(listener)
                    api.connectionError?.let { failure(IllegalStateException(it)) }
                }
            } catch (e: RemoteException) { failure(e) }
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        remote = null
        receive(null)
    }

    fun command(send: (IAfferFree) -> Unit) {
        val api = remote ?: return failure(IllegalStateException("Service offline"))
        worker.execute {
            if (remote !== api) return@execute
            try { send(api) } catch (e: Exception) { failure(e) }
        }
    }

    override fun close() {
        val api = remote
        remote = null
        worker.execute {
            try { api?.unsubscribe(listener) } catch (_: RemoteException) { }
        }
        worker.shutdown()
        if (bound) context.unbindService(this)
        bound = false
    }
}
```

Binding confirms that the service is available. A controller can still be missing, busy or waiting for USB permission. `api.connectionError` in Kotlin or `api.getConnectionError()` in Java returns a displayable status when no current reading is available, or null when readings are fresh. Keep the subscription open while the service retries. On the original Bike, SensorData needs exclusive access to the built-in serial port.

When resolving `org.afferfree/.BikeService` with `PackageManager.GET_META_DATA`, check `serviceInfo.metaData?.getBoolean("org.afferfree.MANAGES_AFFERNET") == true`. This flag means the service owns the [passive Affernet binding and stop fallback](EQUIPMENT.md#built-in-serial-port) for original Bike SensorData. Release any existing Affernet connection before using this provider and let it handle the stock service. Allow time for the initial two-second probe and possible retries. Earlier builds omit the flag.

Subscription starts with the next sample. `api.latest` in Kotlin or `api.getLatest()` in Java returns a defensive snapshot, or null when offline. `onDisconnected()` reports sensor loss while the service stays bound. Android's `onServiceDisconnected` indicates loss of the service process. Recreate a binding after `onBindingDied`. Stop displaying a previously cached reading once `AfferFree.isFresh(sample)` is false, even if the client has not received a disconnect callback.

After a timeout or invalid reply on an active SensorData connection, AfferFree [retries the entire round](EQUIPMENT.md#built-in-serial-port) once. If that retry fails, subscribers receive `onDisconnected()`. During the retry, the previous sample keeps its original timestamp and expires normally after one second. Only a complete new reading, including a genuine zero, produces an `onMetrics()` callback.

## Sample fields

Use constants from [AfferFree.java](../client/src/main/java/org/afferfree/client/AfferFree.java). Presence depends on the machine. Check `containsKey` before interpreting an optional value. A missing field carries no measurement. A zero value can be a real reading.

| Constants | Bundle type | Meaning |
| --- | --- | --- |
| `MACHINE` | String | `BIKE`, `BIKE_PLUS`, `FLATIRON`, `TREAD` or `TREAD_PLUS` |
| `SOURCE` | String | `USB`, `SENSOR_DATA`, `METRICS_SERVICE`, `AURORA_STOCK` or `AURORA_USB` |
| `STOCK_VERSION`, `SPEED_UNIT_RAW` | int | Tread+ Affernet version code and unmodified unit field |
| `CONTROLLER_TIME` | long | Tread+ controller clock. Compare only within one connection. Use `RECEIVED_MS` for age |
| `SPEED_RAW`, `GRADE_RAW`, `TARGET_SPEED_RAW`, `TARGET_GRADE_RAW` | int | Tread+ Affernet and USB actual values and targets, in tenths |
| `SPEED_UNIT_CONFIRMED` | boolean | False on Affernet and USB Tread+. True only with a recognized MetricsService speed unit |
| `METRICS_SPEED`, `METRICS_INCLINE` | double | Tread+ MetricsService current values in the original scale |
| `METRICS_SPEED_UNIT`, `METRICS_INCLINE_UNIT` | String | Canonical speed unit (`mph`, `km/h`, `m/s`) and grade unit (`%`). Empty when omitted |
| `METRICS_UPDATES` | long | Complete updates in this Tread+ subscription, including its initial snapshot |
| `RECEIVED_MS` | long | Android elapsed realtime in ms when the service completed the reading |
| `SEQUENCE` | long | Increasing counter within the service lifetime |
| `RPM`, `RESISTANCE` | int | Bike crank rpm and resistance 0–100. FlatIron resistance is estimated from brake position. |
| `BRAKE_POSITION`, `SYSTEM_STATE` | int | FlatIron USB brake position 0–640 and raw system state. These may be absent from a native Grupetto snapshot. |
| `WATTS` | double | Bike power in watts |
| `ADC` | int | Original Bike sensor reading when available |
| `TARGET_RESISTANCE`, `MOTOR_POSITION` | int | Bike+ target level and reported position counts. Both are separate from the actual level in `RESISTANCE`. |
| `TARGET_WATTS`, `POWER_MODE` | int | Watts while active and optional Titan 5.11 mode (0 off, 1 active) |
| `POWER_TARGET_RESISTANCE` | float | Titan 5.11 power-follow target resistance while active |
| `MOTOR_DRIVER_ID`, `LOAD_CELL_ID` | int | Optional raw Titan 5.11 identifiers. Keep unrecognized codes, including 255, as unknown. |
| `SPEED_MPH`, `TARGET_SPEED_MPH`, `MAX_SPEED_MPH` | double | Tread speed in miles per hour |
| `GRADE_PERCENT`, `TARGET_GRADE_PERCENT`, `MAX_GRADE_PERCENT` | double | Tread incline in percent |
| `MOTOR_RPM` | int | Tread drive motor rpm |
| `PERSON_PRESENT`, `SAFETY_KEY` | int | Tread sensor readings. A key value of 1 means present, 0 means removed |
| `TREAD_LOCKED` | boolean | Tread lock when known. Absence means unknown |
| `TREAD_HEALTH` | int | Independent controller health flags on supported layouts |
| `TREAD_EVENT_COUNT`, `TREAD_LOG_FLAGS` | int | Optional event count and log flags on original Prism |
| `TREAD_LOG_AVAILABLE`, `TREAD_STOP_EVENT` | boolean | Log availability and stop event when reported |
| `WATCHDOG_MAX_IDLE`, `WATCHDOG_RESETS` | int | Optional maximum idle interval in controller units and reset count |

The SensorData reader collects four sequential measurements on the tested Bike, producing about two complete samples per second. `AfferFree.isFresh(sample)` checks the source and timestamp. The maximum age is 2,500 ms for MetricsService and stock Tread+, 1,000 ms for SensorData, 750 ms for Tread+ USB and 500 ms for other USB sources. Lost connections clear snapshots immediately.

Keep the same subscription when the service switches readers. Check `SOURCE` for each sample. MetricsService reports cadence, watts and manual resistance at about one update per second. It supplies no ADC, motor targets or calibration data. Use the matching client library so freshness checks allow for this interval.

For [Tread+](EQUIPMENT.md#tread-aurora), check the equipment service metadata flag `org.afferfree.AURORA_TELEMETRY`. Subscribe to `AfferFree.intent()`. Check `MACHINE=tread_plus` first, then branch on `SOURCE`.

* `aurora_usb` uses the same actual and target fields in tenths. It has no stock version or raw unit flag. `AURORA_SC`, `AURORA_MCB`, `AURORA_STATE`, `AURORA_COUNT`, `MOTOR_RPM`, `AURORA_KEY_RAW`, `AURORA_STOP_RAW`, `PERSON_PRESENT`, `AURORA_WATCHDOG`, `AURORA_WARNING` and `AURORA_FAULTS` are integer diagnostics. The controller clock can repeat while the 16-bit packet counter advances. The legacy USB action excludes Tread+.
* `aurora_stock` keeps current speed and grade separate from targets. The unit field can default to zero. Label speed as provisional and retain the raw unit code.
* `metrics_service` carries a complete pair of current readings. `SPEED_MPH` and `GRADE_PERCENT` are present only when their respective units are known. Use `containsKey` before reading them. Omitted units mean the corresponding value is raw. Never apply the Affernet tenths conversion to this source. It supplies no targets, controller clock, safety state or command channel.

All three Tread+ sources provide readings on the equipment API. [PIN entry and adjustments](EQUIPMENT.md#local-usb-pin-and-controls) take place on the tablet in the app that owns the USB connection. Use the physical stop for emergencies.

## Send motor commands with standalone AfferFree

Use a fresh reading to choose the applicable command. Each example represents a separate request from a user or workout controller. The dashboard does not need to be open.

| Client call | Effect |
| --- | --- |
| `equipment.command { it.setResistance(45) }` | Bike+ resistance 45 |
| `equipment.command { it.setTargetPower(220) }` | Titan 5.11 auto-follow target 220 W (15–800 W) |
| `equipment.command { it.stopTargetPower() }` | End power auto-follow |
| `equipment.command { it.homeMotor() }` | Bike+ homing cycle |
| `equipment.command { it.calibrateBike() }` | Bike+ calibration |
| `equipment.command { it.setSpeed(65) }` | Running Tread belt target **6.5 mph** |
| `equipment.command { it.setIncline(35) }` | Tread grade target **3.5%** |
| `equipment.command { it.stopBelt() }` | Request zero belt speed |

Power requests require a matching controller readback. Use `stopTargetPower()` before returning to resistance control. A zero-watt command is invalid. `setMotorPosition` remains in the interface for compatibility and rejects all requests. See [Bike+ limits](TITAN.md#motor-position-is-read-only).

**Tread parameters are integer tenths.** Speed uses steps of 1 and incline steps of 5. Both top out at 125 or the controller's lower limit. AfferFree checks freshness, reported lock, key, controller state and person detection before adjustments. Start the belt on the machine. A stop request can pass without an unlocked reading. After a stop, the service waits for zero actual and target speed followed by a local restart before accepting another positive speed. See [Tread transport requirements](EQUIPMENT.md#tread).

Wrong equipment, stale readings or unavailable controller state can throw `IllegalStateException`. Out-of-range values can throw `IllegalArgumentException`. Handle `RemoteException` for Binder failures. A successful call indicates the request was handed to the transport. Watch the next reading for the reported target and actual effect. Commands are never queued for a future connection. The original Bike's resistance is manual.

The lower-level [local Binder interfaces](ANDROID.md) also expose model-specific settings and diagnostics.
