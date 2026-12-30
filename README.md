# AfferFree

AfferFree is an MIT-licensed Android service for Peloton Bike, Bike+, Tread and Tread+. It starts on boot and shares live metrics and supported motor commands with other Android apps over Binder. It works offline.

**Original Bike** first tries SensorData for the tablet’s built-in serial port. On supported tablets with Affernet, AfferFree holds a [passive binding](docs/EQUIPMENT.md#built-in-serial-port) during serial reads. If SensorData cannot supply readings, AfferFree can listen to Peloton’s [MetricsService](docs/EQUIPMENT.md#workout-metrics-fallback) for cadence, power and manual resistance.

| Machine | Live metrics | Motor commands | Connections |
| --- | --- | --- | --- |
| Original Bike (V1) | Cadence, watts, resistance, sensor ADC when available | Manual resistance knob | Dedicated FTDI USB serial, built-in SensorData or read-only MetricsService on supported tablets |
| Bike+ (Titan) | Cadence, watts, resistance, targets, motor position | Resistance, verified Titan 5.11 power follow, homing and calibration | USB `317e:a005` |
| Tread (Prism) | Speed, incline, targets, safety key, presence, lock status when known | Guarded speed and incline targets on 2.50 and 2.74, belt stop | USB `317e:a004` |
| Tread (Prism L/B) | Experimental speed, incline and safety telemetry | None | USB `317e:a00e` or `317e:a00f` |
| FlatIron | Experimental cadence, watts, estimated resistance, brake position and state | None | FTDI USB `317e:a00b` |
| Tread+ (Aurora) | [Experimental speed and incline](docs/EQUIPMENT.md#tread-aurora) | [Local USB PIN and controls](docs/EQUIPMENT.md#local-usb-pin-and-controls), [stock adjustments](docs/EQUIPMENT.md#local-adjustments-on-supported-consoles) | G700 USB, Affernet or MetricsService |
| Row (Caesar), Phoenix | [Diagnostics only](docs/EQUIPMENT.md#stock-callback-checks) | None | Platform, `317e:a006` or `317e:a00d` |

**Hardware status** — Experimental. A separate Android app received [live SensorData readings on a stationary original Bike](docs/EQUIPMENT.md#hardware-verification). A [Bike+ tester](https://github.com/doudar/AfferFree/issues/1) reported working USB telemetry. Original Bike readings under load, the FTDI adapter and physical Tread operation still need verification. Tread+ (Aurora) uses a different controller.

## Install and start

**Tread+ owners** should open the dashboard with the belt stopped and the deck clear. [G700 USB setup](docs/EQUIPMENT.md#automatic-g700-usb-handoff) runs automatically and can request a belt stop. Accept Android’s USB prompt for the equipment adapter. Check the reader name, packet number, speed and incline. On MetricsService, look for a rising **Updates** count. Include the console units when reporting readings. No motion test is needed. If offline, include the USB message and **Check stock callback** result.

Row and Phoenix owners can also check one callback while the equipment is idle.

Download the service APK and the client AAR from the same [GitHub release](https://github.com/doudar/AfferFree/releases) or [CI build](https://github.com/doudar/AfferFree/actions/workflows/build-release.yml). A build labeled `test-key` uses a temporary signing certificate. An installed APK with a different signature must be uninstalled before installing that build.

For a local build use JDK 17 or 21, Android SDK 36 and the included Gradle wrapper. Set `ANDROID_HOME` or use Android Studio's `local.properties`. In PowerShell, replace `DEVICE` with the intended host from `adb devices -l`.

```powershell
.\gradlew.bat :app:assembleDebug :client:assembleRelease
adb -s DEVICE install -r app/build/outputs/apk/debug/app-debug.apk
adb -s DEVICE shell am start -n org.afferfree/.Dashboard
```

Launch once after installation so Android can deliver boot broadcasts. Closing the dashboard leaves the sticky foreground service running. Boot, unlock and package updates reuse the same service. After a force-stop, launch it again. Startup polls for metrics and sends no motor commands.

On an original Bike tablet, leave SensorData installed and unlock the tablet. AfferFree selects it automatically when there is no selected USB controller. On a shared G700 tablet with no platform setting, AfferFree needs a complete Bike reading before it identifies the machine. This fallback leaves Affernet alone.

**Only one reader can hold the built-in serial port.** After two consecutive failed reads, AfferFree tries Peloton’s read-only MetricsService so both apps can show the ride. If no complete reading is available and AfferFree still holds a passive binding to Affernet, it releases the binding and asks Android once to stop Affernet before retrying SensorData. Other clients can keep Affernet running.

For USB, attach one supported controller and grant access when prompted. For a dedicated original Bike FTDI adapter, choose AfferFree from Android's USB chooser. A conflicting platform or diagnostic controller prevents the adapter from opening. Access may need to be granted again after unplugging.

**Bike+ opens and closes without readings?** Use the separate [USB debug build and capture guide](docs/BIKE_PLUS_USB.md). It records interface claims, CDC setup, initial transfers and per-second byte and sample counts. Give AfferFree exclusive access to the controller during the test. A second reader can lose its connection when Android claims the USB interfaces.

## Connect another Android service

The [client library](client) provides one binding for all three machines. Copy `client/build/outputs/aar/client-release.aar` into your app's `libs` folder and add `implementation(files("libs/client-release.aar"))` to the app dependencies. The AAR declares the normal install-time permission `org.afferfree.permission.BIKE` and package visibility.

```kotlin
context.bindService(AfferFree.intent(), connection, Context.BIND_AUTO_CREATE)
```

Use `IAfferFree.Stub.asInterface(binder)` in `onServiceConnected`. Subscribe to updates, read a snapshot or send a command from a worker thread. A successful binding connects you to the Android service. Check `api.latest` for a live reading. When it is null, `api.connectionError` explains why. Use `AfferFree.isFresh(sample)` to expire cached readings after 500 ms for USB, 1 second for SensorData or 2.5 seconds for MetricsService or Tread+. Commands are never replayed on reconnect.

Use the matching APK and AAR from the same build to recognize all supported sources. Existing 0.2.1 clients and new clients using `AfferFree.usbIntent()` receive USB readings only.

- [Optional Grupetto fallback](docs/CLIENT.md#optional-grupetto-fallback) lets an app use Grupetto's live measurements when standalone AfferFree is unavailable.
- [Client integration](docs/CLIENT.md) covers the complete subscription lifecycle, units, commands and error handling.
- [Legacy Binder compatibility](docs/ANDROID.md) covers `IV1Interface`, `IBikeInterface` and `ITreadInterface` for existing clients. Bind to the AfferFree package.
- [Bike and Tread protocols](docs/EQUIPMENT.md) and [Bike+ protocol](docs/TITAN.md) document the serial formats and hardware limits.

## Desktop reader

The desktop CLI shares the Java protocol implementation and uses jSerialComm. With JDK 17 or newer, the desktop-only build works without the Android SDK. On macOS or Linux use `./gradlew` and the generated `bin/afferfree` script.

```powershell
.\gradlew.bat -PdesktopOnly :protocol:test :cli:test :cli:installDist
$af = ".\cli\build\install\afferfree\bin\afferfree.bat"
& $af replay examples/bike.bin bike
& $af replay examples/synthetic.bin
& $af replay examples/tread.bin tread
& $af encode resistance 45
& $af encode incline 3.5
& $af help
```

Each sample file contains four synthetic readings. The third Bike sample reports 86 rpm, 219.5 W and resistance 44. The third Tread sample reports 6.5 mph at 3.0% grade. The `encode` command only prints bytes.

```powershell
& $af list
& $af monitor auto
& $af monitor bike COM4
& $af monitor tread COM5
& $af monitor flatiron COM7 captures/flatiron.bin
& $af replay captures/flatiron.bin flatiron
New-Item -ItemType Directory -Force captures
& $af monitor plus COM6 captures/ride.bin
& $af replay captures/ride.bin v2
& $af inspect COM6 diagnostics
```

Stop a monitor with Ctrl+C before opening the same port again. Automatic selection looks for exactly one Bike+, FlatIron or Tread. Select `bike` explicitly for generic USB serial adapters. Captures require a new filename and may include equipment identifiers. Keep them private. The monitor prints the replay format for the connected controller.

## Build and release

```powershell
.\gradlew.bat :protocol:test :cli:test :app:lintDebug :client:lintDebug
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :client:assembleDebugAndroidTest
.\gradlew.bat :app:assembleRelease :client:assembleRelease :cli:distZip sourceZip
```

[Android verification](docs/ANDROID.md#verification) includes the cross-app emulator test and boot check. The [GitHub Actions workflow](.github/workflows/build-release.yml) builds and tests pull requests. Each merge or direct push to `main` automatically increments the patch version and Android version code, then publishes a standard [GitHub release](https://github.com/doudar/AfferFree/releases) after verification. See [release setup](docs/RELEASING.md) for signing, versioning and artifact verification.

## License

Original AfferFree code is under the [MIT License](LICENSE). See [third-party notices](docs/THIRD_PARTY.md) for the Gradle wrapper and desktop library. No vendor APK or extracted vendor code is distributed. Only the built-in serial connection requires SensorData on the tablet.
