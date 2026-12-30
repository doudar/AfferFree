# Controller identification and protocols

The Android service and desktop CLI use the same parsers. All offsets below are zero-based. The live transports are exclusive. Do not connect a second serial reader to a port in use by another service.

## Source selection

AfferFree checks both `peloton_platform` and `peloton_platform_variant` on discovery and reconnect. Affernet 3.x reports FlatIron as a `titan` parent with a `flatiron` variant. That variant or USB `317e:a00b` selects the read-only FlatIron reader. A dedicated USB ID can also identify equipment when the setting is missing or `unknown`. If Android restricts either setting, the other key, dedicated USB devices and the original Bike tablet's SensorData path remain available.

AfferFree uses one source of readings at a time. A supported USB controller takes priority when it agrees with the platform. A conflicting identity, a bootloader or a diagnostic-only platform prevents a USB connection. Without one, an original Bike tablet can use its built-in serial port through SensorData. If SensorData is unavailable or fails to recover, AfferFree tries read-only workout metrics. A lost connection clears the current reading.

Connect one supported controller or dedicated serial adapter. AfferFree checks the controller identity before using the Bike+ or Tread protocol. It considers a generic FTDI adapter only after Android grants access. Unplugging a controller discards its readings. No command is retried on a new connection.

On G700 and PLTN-ATR tablets, a selected Titan USB controller (`317e:a005`)
keeps the Bike+ path even while USB permission is pending. After the Titan
handshake and a live reading, AfferFree reports both actual and target
resistance. Grupetto uses that feedback for ANT+ FE-C. The ANT+ channel
runs in Grupetto. AfferFree needs the USB connection to control the Bike+.

## Original Bike

### Built-in serial port

RB1VO and RB1VQ tablets (including `PLTN-RB1VO-2`) support the original Bike directly. G700 and PLTN-ATR tablets can also run on a Bike+. When no USB controller is selected, AfferFree checks the Android global setting `peloton_platform` on these shared tablets.

- `v1` selects the original Bike. Any other nonblank value, including `titan`, disables the internal Bike reader.
- If the setting is missing or blank and the USB check completed without a controller, AfferFree tries a read-only SensorData connection. The stock component must advertise the Bike action and category. AfferFree identifies the Bike only after a complete valid reading. It never binds to or stops Affernet in this mode.

AfferFree waits for user unlock and binds explicitly to `com.peloton.service.SensorData/com.peloton.sensor.SensorService`. The intent uses action `android.intent.action.peloton.SensorData` and category `com.peloton.sensor.category.BIKE`. This separate, preinstalled service has access to the internal serial port. AfferFree needs no root access, system signature or changes to serial port permissions.

Keep the port free for SensorData. On the tested Bike, the stock reader held `/dev/ttyO0` exclusively. [A report from an RB1VQ owner](https://github.com/doudar/AfferFree/issues/3) describes Peloton's home app rebinding Affernet about every 30 seconds. Recreating that service can cause a fresh serial probe during a SensorData read.

On dedicated Bike tablets or a G700/PLTN-ATR reporting `v1`, AfferFree tries one passive binding after connecting to SensorData and before the first read. It binds to `com.onepeloton.affernetservice/.AffernetService` with the `com.onepeloton.affernetservice.IV1Interface` action. Android can start the service. AfferFree waits up to two seconds for the binding. Once connected, it allows two seconds for the initial probe and keeps the service alive across launcher rebinds. AfferFree registers no sensor callback and sends no Binder requests to Affernet. SensorData can still work when Affernet is absent or access is denied.

Once SensorData has returned a complete reading, a timeout or invalid reply discards the entire round. AfferFree retries once on the same connection after 50 ms, even if Affernet is unavailable. The retry requests each field in sequence with fresh request IDs. A valid reading resets the miss count. An initial read failure, a lost binding or a second consecutive miss goes through the normal disconnect and reconnect path.

After two consecutive failed attempts with a live passive binding, AfferFree tries [MetricsService](#workout-metrics-fallback) while leaving Affernet running. A failed SensorData reconnect after a missed round counts as the second attempt.

If MetricsService is unavailable or fails before a complete reading, AfferFree releases the live binding and calls `stopService` once on Affernet. Other clients may keep Affernet running or restart it. AfferFree retries SensorData after one second, backing off to eight seconds, without repeating the bind or stop attempt. Switching to USB or shutting down releases the binding without a stop request.

[SensorDataLink](../app/src/main/java/org/afferfree/SensorDataLink.java) uses Android Messenger one-shot reads (message 12) with a unique `requestId`, a fixed comma-separated hex `command` and a reply Messenger. Only message 14 with a matching ID supplies a `responseHexString`. The first poll identifies a combined or four-frame sensor. A complete four-frame reading lets the next poll queue all four queries below. Each round has a single one-second deadline. Late, malformed or incomplete replies never fill gaps in another reading. SensorData carries no calibration or motor requests.

### USB serial

Use a dedicated port at **19,200 baud, 8N1**, with no flow control. Android supports the FT232R and FT231X identifiers `0403:6001` and `0403:6015`. Each FTDI bulk input packet has a two-byte status prefix. The 19,200 baud divisor is 156.25, encoded as `809C`. See the [FTDI USB protocol definitions](https://github.com/torvalds/linux/blob/master/drivers/usb/serial/ftdi_sio.h).

### Shared measurements

| Measurement | Request in hex | Reply digits | Reading |
| --- | --- | --- | --- |
| Cadence | `F5 41 36 F6` | 3 | rpm |
| Power | `F5 44 39 F6` | 5 | tenths of a watt |
| ADC | `F5 4A 3F F6` | 4 | raw sensor value |
| Resistance | `F5 49 3E F6` | 3 or 4 | manual knob level 0–100 |

Requests contain a start byte, measurement ID, sum of the first two bytes modulo 256 and terminator. Replies use `F1 ID LENGTH DIGITS SUM F6`. The ASCII digits are least significant first. The sum covers the header, length and digits modulo 256. For example, the power digits `59120` represent 2,195 tenths or 219.5 W. Binder BikeData uses hundredths of a watt. The unified AAR reports watts directly.

A complete round yields one reading. The live reader rejects a mismatched measurement, bad length, non-decimal digit, checksum failure, timeout or incomplete round. The capture reader also accepts a missing ADC field and the tablet's 12-byte zero-padded fields. Some controllers return an 11-byte combined `E1` reply with a six-byte binary payload and XOR checksum. AfferFree reports the sensor's own watt value on that path. Its low-cadence behavior has not been checked on hardware.

An explicit FTDI calibration-table read requests indices 0 through 30 using `F7 INDEX SUM F6`. AfferFree expects a four-digit `F1 F7` reply for each. It never writes the table. Calibration corrections or power estimates maintained by other apps can differ from direct sensor readings.

### Hardware verification

A stationary `PLTN-RB1VO-2` on Android 11 with SensorData 2.8.3016 delivered cadence, watts, manual resistance and ADC to a [separate Android test client](ANDROID.md#original-bike-hardware-check) about twice a second. The USB-only binding stayed empty. With the port already in use, the equipment binding reported a timeout. Readings while pedaling, RB1VQ and G700/PLTN-ATR hardware, FTDI and calibration-table reads still need physical verification.

## Workout metrics fallback

On an unlocked original Bike without a selected USB controller, AfferFree checks for Peloton’s MetricsService after the SensorData attempt and any applicable serial retries. The same rule applies to a G700 or PLTN-ATR with a missing platform after a successful USB scan. In that case a complete, valid Bike sample is required before identifying the machine. An explicit Bike+, Tread or Row platform on a shared tablet excludes this fallback.

AfferFree releases the serial connection before subscribing to `com.onepeloton.workoutservices.app`. The service must expose `com.onepeloton.workoutservices.metrics.IMetricsServiceInterface` and grant access. AfferFree registers one callback and reads current power, cadence and resistance from the same Bike update. The first complete reading releases any passive binding without stopping Affernet, even if the stream later stalls. AfferFree sends no requests to start or end a workout, control the Bike or change calibration.

The dashboard labels this source **MetricsService**. If the service sends nothing, try opening a Peloton ride. AfferFree allows five seconds for a first complete sample and six seconds between samples. If that window expires, it detaches the listener and retries from SensorData with the normal backoff. A selected USB controller takes priority at the next device check.

## FlatIron

The Android reader and CLI select `flatiron` only with USB `317e:a00b` for direct reads. The original Bike and FlatIron both use FTDI, with different setup and framing. FlatIron uses 115,200 baud. The only request is a ride-data read every 33 ms, with a 200 ms reply budget. The unencoded request holds a one-byte sequence, read type 0, category 2, command 0, length 0 and CRC-16/KERMIT (high byte first). COBS encoding, a zero terminator and padding produce a 64-byte write.

A valid acknowledgement echoes the sequence, category and command with type 4 and a six-byte payload. The payload holds one byte of cadence, big-endian 16-bit brake position and whole watts, then a state byte. The [reader](../protocol/src/main/java/org/afferfree/protocol/FlatironSession.java) checks the checksum and range before publishing. It interpolates the 20-point resistance curve with session-local brake smoothing and hysteresis. Watts come directly from the packet, so readings can differ from the stock power filter.

The CLI captures 13 decoded bytes per reply. Replay checks the CRC and estimates resistance without time-based smoothing. No brake, power-meter, reprogramming or reset commands are implemented. USB hardware verification is still needed.

## Tread+ (Aurora)

On Android, the service checks `Settings.Global["peloton_platform"]` before selecting a USB controller, including after boot, a grant or a reconnect. An explicit `aurora` or `aurora-` variant takes precedence over a shared G700 tablet and any USB grant. The FTDI IDs `0403:6001` and `0403:6015` alone cannot identify a Tread+. If the platform changes to Aurora, the service releases its previous reader. USB `317e:a008` identifies Aurora Refresh even when the platform setting is missing.

**Live readings require an explicit `aurora` or `aurora-refresh` platform.** A dedicated USB ID alone enables diagnostics. Conflicting or simulated variants cannot start live readings. A G700 can also advertise `ITreadInterface`, which belongs to the standard Tread.

### Automatic G700 USB handoff

**Open the app only with the belt stopped and the deck clear.** On a confirmed
Aurora G700 with a single matching FTDI adapter (`0403:6015`), Android may ask
for USB access. A foreground launch starts setup automatically. Boot, a report
and an equipment API subscription cannot initiate a takeover.
A dashboard opened automatically by cable attachment also stays passive.
If you deny USB access, leave the app and reopen it to allow a new prompt.
The same visit never prompts repeatedly for the same adapter.

On Affernet 3.6.2 the app requests a stop of the stock service. Android 13 and
earlier also allow a background process cleanup request. Bound system clients
can keep the port busy. The app requires an exclusive USB claim, leaves any
kernel driver attached and requests that Android restart Affernet after release
if Android accepted the stop. If access fails, look for the USB result and the
fallback provider. Reopen Peloton if its service does not return.

The reader checks framing, checksum, limits, packet sequence and controller
time before accepting a stream. A gap of 750 ms or a frozen clock ends the
connection. The report separates actual speed and grade from their targets.
The dashboard shows the hardware lock independently of local PIN verification.
Raw diagnostic fields from another reader cannot authorize a command.

After the first successful handoff from Affernet, a verified smart card 107
and motor board 86 can receive one fixed zero-speed request. The app records
the attempt per app and tablet boot before sending. It checks subsequent
target speed, actual speed and motor RPM for zero. A short transfer, missing
confirmation or maintenance reconnect never retries the request.
Use the physical stop for emergencies. Hardware validation is pending.

### Local USB PIN and controls

On a supported direct connection, **Tread+ PIN and controls** manages a
four-digit PIN for this app on this tablet. AfferFree and Grupetto have
separate PINs. Choose a PIN distinct from Peloton's. The app stores a
verifier outside Android backups and keeps its key in Android Keystore.
Changing the PIN requires the current one. Repeated failures delay further
attempts. Keep the PIN private and out of reports.

* With the belt stopped, incline settled and safety key inserted, the
  keypad opens on the dashboard for setup or entry. Cancel to keep
  viewing readings. Reopen **Tread+ PIN and controls** to try again, or
  select **Change local PIN** while locked. Saving a PIN leaves the
  hardware lock unchanged. Unlocking requires a separate PIN entry.
* **Enter PIN to unlock** checks fresh controller status again before the
  request. The app waits for the controller to report an unlocked state.
  An open hardware lock alone never authorizes adjustments.
* An authenticated session refreshes the enabled watchdog while readings
  remain valid. Removing the key or losing the stream revokes control.
  A hardware lock always requires fresh PIN entry. Reconnecting cannot replay
  an unlock. **Lock Tread+** requests a lock at rest. The app also requests
  a lock after 45 seconds at rest or when hidden at rest. Check the hardware
  result on the console. The app cannot confirm a lock after disconnection.
* During an existing steady run, use **−0.1** or **+0.1** under speed
  for a 0.1 mph step, or **−0.5** or **+0.5** under grade for a
  0.5 percentage point step. Confirm the displayed target within
  five seconds. The next fresh packet must still show a runner, key, unlocked
  hardware, enabled detection, normal controls and no warnings or faults.
  Changes at the physical controls cancel an outstanding confirmation. The
  app waits for target feedback and settled readings before another step.

Use the physical controls to start and stop. The local PIN does not modify
your Peloton passcode. No remote client receives the PIN or control authority.

The dashboard can share a USB stream through the equipment binding. After
the dashboard closes, an active subscriber keeps the stream alive. The reader
allows 15 seconds for a client to connect before releasing an unused port.

### Stock and workout readers

When USB is unavailable, AfferFree listens to the stock `IAuroraInterface` after Android user unlock.

The first packet establishes a baseline. A later packet must advance the controller clock before the dashboard or [equipment binding](CLIENT.md#sample-fields) receives a reading. Repeated times cannot keep the reading alive. A service disconnect, malformed packet, time reversal or 2.5 seconds without progress clears it. The service releases the callback before trying MetricsService. Legacy Prism and USB-only clients stay offline.

Speed and grade use tenths. Current and target readings remain separate. **The mph interpretation is provisional.** A zero unit code can be unset. Other unit codes, negative readings and values outside the supported range are withheld. Check the console units before relying on speed. The stock callback publishes no lock, key, presence or motor state on the equipment API.

**If Affernet is unavailable, blocked or stops delivering valid updates**, AfferFree tries the existing Workout Services subscription on confirmed Aurora only. Each update must contain both `speed.current` and `incline.current` in the same `metrics_tread_map`. A single cached pair or a burst at registration cannot establish a live stream. Allow five seconds to establish readings. A 2.5-second gap or change of units ends the subscription. After a failure the service retries available readers with backoff.

The dashboard shows the number of complete updates. It labels unitless readings **raw**. Compare them with the console and record its units. These values have no implied scale. MetricsService exposes no verified Tread Lock or safety key state and no belt or grade control. Android user unlock only permits service access. It says nothing about Tread Lock.

With the belt stopped, open AfferFree. If no fresh readings are available, the dashboard shows the tablet, app and service versions, visible stock actions, MetricsService access and USB IDs with AfferFree’s own grants. Reopen the dashboard to refresh that information. A silent controller at rest is inconclusive.

### Local adjustments on supported consoles

**MetricsService and the equipment API are read-only on Tread+.** A separate,
direct stock connection can offer **Adjust speed or incline** on an eligible
console. This is experimental and has only been exercised with synthetic
inputs. Use the physical controls for starting, stopping and emergencies.

The stock option requires a system installation of Affernet 3.0.1 and matching
smart card 107 and motor board 86 status. The app waits for a positive unlock
notification in the current connection. An already unlocked console may never
send one. The app also checks the hardware lock, safety key, runner detection,
actual motion, warnings, active errors, packet integrity and progress. No
reading can change a lock or enable a bypass. The stock service retains its
own Tread Lock check.

Each confirmation permits one 0.1 mph or 0.5 percentage point step within
the controller's limits during a steady run. A changed target, stalled
stream, removed key, disconnected provider or expired confirmation prevents
that step. The stock call is one-way. The app requires target feedback and
settled readings before another step. It never queues or retries a request.
The stock reader leaves PIN handling to Peloton.

The hardware checks, notification timing and physical response still need
controlled bench validation. A Tread+ diagnostics report only needs readings.

## Stock callback checks

The dashboard refreshes service metadata on entry. **Check stock callback** uses the current Tread+ subscription if available. Otherwise it requests one data callback from the installed stock package. The app checks the service component, version and Binder descriptor. It uses only register and unregister (transactions 1 and 2), sends the callback binder alone on 2.4.444 and includes its package name on newer builds. The caller waits at most 3.5 seconds. A silent controller at rest gives an inconclusive result. These checks publish no workout data and never request USB access.

| Identity | Stock action in `com.onepeloton.affernetservice` | Expected data |
| --- | --- | --- |
| Aurora | `IAuroraInterface` | 68, 74, 76 or 79 TreadData fields. Live speed, grade and targets on confirmed platforms. The check shows raw speed and grade. |
| Row / Caesar (`317e:a006`) | `ICaesarInterface` | 84 fields. Shows power and stroke rate. |
| Phoenix (`317e:a00d`) | `phoenix.IPhoenixInterface` | Two length-prefixed 28-byte records. The 3.6.2 reader accepts two optional integer arrays and shows only their lengths. |

The supported stock builds are 2.4.444, 2.4.490, 3.0.1, 3.4.1 and 3.6.2. Phoenix appears in the last two. Other versions get metadata only. V3 (`317e:a007`), the Aurora simulator and recognized bootloaders do not open a reader. The dashboard omits raw packets and identifiers from the callback. Row and Phoenix remain diagnostic only.

## Tread

The original **Prism** uses USB `317e:a004` at 115,200 baud. On Android, a missing, restricted or unknown platform allows telemetry only. Adjustments require both `a004` and an explicit `prism` identity. Prism L (`317e:a00e`) and Prism B (`317e:a00f`) use the same envelopes for telemetry only. Tread+ uses a separate service contract.

### Discovery and polling

1. Send `F5 00 26 F6`. The 256-byte reply starts with `DE AD FE ED C0 FF EE C0`. Little-endian firmware minor and major shorts are at 24 and 26.
2. From version 2.30, read the feature bitmap at 32. Bit 3 advertises checked footers. Bit 7 advertises the sleep and lock field. A checked platform reply has an eight-bit sum over bytes 0–250 at 251 and `FE ED DE AD` at 252.
3. Send an 88-byte little-endian request. Offsets 0, 4, 8 and 12 hold the 32-bit magic `C0DEFEED`, operation, data length and command type 2. The 64-byte data area starts at 16. Offset 80 holds the sum of bytes 0–79 modulo 65536. Bytes 82–83 are zero. The final word is `DEADBEEF`.
4. Poll operation `F7F602F4` has one zero byte of data. It leaves the inactivity timer alone. Firmware before 2.22 returns 206 bytes. Newer firmware returns 256 bytes. Every report begins with `C0 EE FF C0`. For checked reports, require `EF BE AD DE` at 250 and the big-endian sum of bytes 0–249 at 254.

| Offset | Status value |
| --- | --- |
| 16–19 | Motor board firmware |
| 52 | Motor board state. `AA` is normal |
| 54–57 | Error flags |
| 87–91 | Speed unit, ratio, maximum speed, maximum grade, zero-incline ADC |
| 92–95 | Actual speed, actual grade, target speed, target grade in tenths |
| 96–97 | Person present and detection enabled |
| 108–111 | Smartcard firmware |
| 128 | Smartcard state. `AA` is awake |
| 134–135 | Emergency key and action button |
| 139 | Safety line |
| 152–153 | Motor rpm field. The compatibility reader uses the low byte |
| 195 | Control flags in the low nibble |
| 201–204 | Independent 32-bit health flags on confirmed layouts |
| 205 | Unsigned sleep and lock status when supported. Zero is awake and unlocked |

### Prism versions and motor requests

For L/B, first seen in 3.x, the reader uses little-endian board hardware at 12–15 and health at 201–204. Bit 7 adds a one-byte lock at 205. Bit 9 adds two little-endian ADC shorts and a flag after the optional lock. The public dual-knob feature also requires tablet ODM SKU `PLTN-RTR01`, available on Android 12 or newer.

Original Prism (`a004`) requires checked identification and a matching checked smartcard report for 2.50 or 2.74 to decode the full health and lock fields. Bit 7 advertises the lock independently. An unknown layout, an unchecked report or an absent capability leaves the lock unknown. A controller reporting health flags with an unlocked status remains ineligible for adjustments. These versions also expose event count, log flags, maximum idle interval and watchdog resets. They do not enable L/B calibration fields.

The speed operation is `F70915F4` and incline is `F70A16F4`. Both carry the target in byte 16 and a zero-padded data length of 64. An 84-byte reply must match the command and header. For checked replies, require a little-endian sum at 76 and final word at 80. A failed request invalidates the direct session. Control requests are never retried automatically.

AfferFree translates Binder transactions 45 and 46 and the client library's speed and incline methods into direct USB requests. Adjustments require zero health flags and a fresh checked report with the advertised lock field, the safety key, a ready controller and a runner when person detection is enabled. Firmware without the lock field can still provide readings and accept a stop request. AfferFree never changes the PIN, overrides the key, enables a locked belt or starts a stopped belt remotely.

A stop request blocks further positive speed requests on that connection until the Tread reports both actual and target speed at zero and then reports a local restart. A second stop request can always pass.

Speed and grade requests use the [published Tread ranges and increments](https://www.onepeloton.com/en-GB/tread/specs), bounded by the reported maxima. See [Peloton's Tread Lock description](https://support.onepeloton.com/s/article/360060884531-Tread-Lock?language=en_US). Use the physical controls for emergency stopping. A Binder or USB acknowledgement cannot confirm a physical stop.

The CLI accepts decimal mph and percent for `encode speed 6.5` and `encode incline 3.5`. The corresponding live forms are `send PORT speed 6.5`, `send PORT incline 3.5` and `send PORT stop-belt`. Replay checked 256-byte captures with `tread`, unverified 256-byte captures with `tread256`, and 206-byte captures with `tread206`. Capture files can contain device identifiers.

**Verification limits** — All Tread packets, commands, responses and interlock transitions were tested with synthetic fixtures. Physical USB access, measurement scaling across regional firmware, and controller behavior remain unverified.
