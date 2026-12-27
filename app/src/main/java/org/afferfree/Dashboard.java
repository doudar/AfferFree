package org.afferfree;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import org.afferfree.client.AfferFree;
import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.V1Status;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Dashboard extends Activity implements ServiceConnection {
    private enum Action {
        RESISTANCE("Resistance", Control.RESISTANCE),
        POWER("Target power (W)", Control.POWER),
        POWER_OFF("Stop power auto-follow", Control.POWER_OFF),
        RAMP_UP("Ramp up rate", Control.RAMP_UP),
        RAMP_DOWN("Ramp down rate", Control.RAMP_DOWN),
        LIMIT("Maximum resistance", Control.MAX_RESISTANCE),
        CADENCE("Minimum update RPM", Control.MIN_RPM),
        IMMERSIVE("Immersive resistance (0 off, 1 on)", Control.IMMERSIVE),
        BASELINE("Immersive baseline", Control.BASELINE),
        STALL("Stall threshold", Control.STALL),
        HOME("Home motor", Control.HOME),
        CALIBRATE("Calibrate", Control.CALIBRATE),
        CLEAR("Clear firmware errors", Control.CLEAR_ERRORS),
        CLOCK("Sync clock", Control.SYNC_TIME),
        GRADE("Incline (%)", Prism.Control.INCLINE),
        SPEED("Speed (mph)", Prism.Control.SPEED),
        STOP("Stop belt", Prism.Control.SPEED);

        final String label;
        final Control command;
        final Prism.Control tread;

        Action(String label, Control command) {
            this.label = label;
            this.command = command;
            this.tread = null;
        }

        Action(String label, Prism.Control command) {
            this.label = label;
            this.command = null;
            this.tread = command;
        }

        boolean takesValue() { return tread == null ? command.takesValue() : this != STOP; }

        int hint() {
            return switch (this) {
                case GRADE -> R.string.grade_range;
                case SPEED -> R.string.speed_range;
                case STOP -> R.string.stop_hint;
                default -> R.string.direct;
            };
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private BikeService bike;
    private Machine displayed;
    private boolean bound, sending;
    private boolean automaticAttachment, suppressThisVisit;
    private String displayedSource;
    private boolean displayedUsbControls;
    private AuroraAdjustments.Controls displayedSteps;
    private AuroraReader.Sample displayedAurora;
    private TreadMetrics displayedMetrics;
    private Action selected;
    private Button command, send, checkCallback;
    private java.util.concurrent.Future<?> callbackCheck;
    private boolean displayedReadOnly;
    private EditText value;
    private TextView range, state, hint, watts, rpm, resistance, details;
    private TextView firstLabel, secondLabel, thirdLabel, controller, actionTitle, actionHint;
    private View actions, readings, metricsTitle;

    // A default USB handler can start the dashboard without an explicit visit. Remember the
    // visit separately from the launch Intent, which Android retains on a return from Recents.
    static boolean automaticAttachment(Intent intent, Bundle saved) {
        return UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())
                && (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
                && (saved == null || saved.getBoolean("automaticAttachment", true));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        automaticAttachment = automaticAttachment(getIntent(), saved);
        setContentView(R.layout.dashboard);
        View screen = findViewById(R.id.screen);
        screen.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        command = findViewById(R.id.command);
        send = findViewById(R.id.send);
        checkCallback = findViewById(R.id.check_callback);
        checkCallback.setOnClickListener(v -> checkCallback());
        findViewById(R.id.aurora_adjust).setOnClickListener(v -> {
            if (displayedUsbControls) AuroraAdjustments.showUsb(this);
            else AuroraAdjustments.show(this);
        });
        findViewById(R.id.aurora_slower).setOnClickListener(v -> AuroraAdjustments.speed(this, displayedUsbControls, false));
        findViewById(R.id.aurora_faster).setOnClickListener(v -> AuroraAdjustments.speed(this, displayedUsbControls, true));
        findViewById(R.id.aurora_lower).setOnClickListener(v -> AuroraAdjustments.incline(this, displayedUsbControls, false));
        findViewById(R.id.aurora_higher).setOnClickListener(v -> AuroraAdjustments.incline(this, displayedUsbControls, true));
        value = findViewById(R.id.value);
        range = findViewById(R.id.range);
        state = findViewById(R.id.state);
        hint = findViewById(R.id.hint);
        watts = findViewById(R.id.watts);
        rpm = findViewById(R.id.rpm);
        resistance = findViewById(R.id.resistance);
        details = findViewById(R.id.details);
        firstLabel = findViewById(R.id.first_label);
        secondLabel = findViewById(R.id.second_label);
        thirdLabel = findViewById(R.id.third_label);
        controller = findViewById(R.id.controller);
        actionTitle = findViewById(R.id.action_title);
        actionHint = findViewById(R.id.action_hint);
        actions = findViewById(R.id.actions);
        readings = findViewById(R.id.readings);
        metricsTitle = findViewById(R.id.metrics_title);
        select(saved == null ? Action.RESISTANCE : Action.valueOf(saved.getString("command")));
        command.setOnClickListener(v -> {
            boolean treadmill = displayed == Machine.TREAD;
            Action[] actions = Arrays.stream(Action.values()).filter(a -> (a.tread != null) == treadmill)
                    .toArray(Action[]::new);
            String[] labels = new String[actions.length];
            for (int i = 0; i < actions.length; i++) labels[i] = actions[i].label;
            new AlertDialog.Builder(this).setTitle(R.string.select)
                    .setItems(labels, (dialog, i) -> select(actions[i])).show();
        });
        send.setOnClickListener(v -> sendSelected());
    }

    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString("command", selected.name());
        saved.putBoolean("automaticAttachment", automaticAttachment);
        super.onSaveInstanceState(saved);
    }

    private void select(Action action) {
        selected = action;
        command.setText(getString(R.string.command_format, action.label));
        value.setText("");
        value.setError(null);
        value.setVisibility(action.takesValue() ? View.VISIBLE : View.GONE);
        value.setInputType(InputType.TYPE_CLASS_NUMBER
                | (action.tread == null ? 0 : InputType.TYPE_NUMBER_FLAG_DECIMAL));
        range.setText(action.command != null && action.takesValue()
                ? getString(R.string.range, action.command.min, action.command.max) : getString(action.hint()));
    }

    private void sendSelected() {
        BikeService controller = bike;
        if (controller == null || sending) return;
        Action action = selected;
        String input = value.getText().toString();
        Integer number;
        try {
            if (action.tread == null) {
                number = input.isEmpty() ? null : Integer.valueOf(input);
                action.command.encode(number);
            } else {
                number = action == Action.STOP ? 0 : new BigDecimal(input.replace(',', '.'))
                        .movePointRight(1).intValueExact();
                action.tread.encode(number);
            }
        } catch (IllegalArgumentException | ArithmeticException e) {
            value.setError(range.getText());
            return;
        }
        sending = true;
        send.setEnabled(false);
        writes.execute(() -> {
            String result;
            try {
                if (action.tread == null) controller.send(action.command, number);
                else controller.adjust(action.tread, number);
                result = getString(R.string.sent, action.label);
            } catch (IllegalStateException | IllegalArgumentException e) {
                result = e.getMessage();
            }
            String feedback = result;
            ui.post(() -> {
                sending = false;
                if (!isDestroyed()) Toast.makeText(this, feedback, Toast.LENGTH_SHORT).show();
            });
        });
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            render();
            ui.postDelayed(this, 150);
        }
    };

    private void checkCallback() {
        Machine target = displayed;
        if (bike == null || target != bike.machine() || ControllerProbe.action(target) == null) return;
        checkCallback.setEnabled(false);
        hint.setText(R.string.checking_callback);
        BikeService service = bike;
        callbackCheck = writes.submit(() -> {
            if (service.machine() != target) return;
            TreadMetrics metrics = service.treadMetrics();
            String result = metrics != null ? metrics.summary() : ControllerProbe.inspect(getApplicationContext(), target);
            if (Thread.currentThread().isInterrupted()) return;
            ui.post(() -> {
                if (isDestroyed() || displayed != target || bike != service) return;
                hint.setText(result);
                checkCallback.setEnabled(true);
            });
        });
    }

    private void stepButton(int id, boolean enabled) {
        View button = findViewById(id);
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.5f);
    }

    private void renderSteps(AuroraAdjustments.Controls steps) {
        if (steps != null && steps.pinReady()) AuroraAdjustments.promptIfReady(this);
        if (java.util.Objects.equals(steps, displayedSteps)) return;
        displayedSteps = steps;
        int visible = steps == null ? View.GONE : View.VISIBLE;
        findViewById(R.id.aurora_speed_steps).setVisibility(visible);
        findViewById(R.id.aurora_incline_steps).setVisibility(visible);
        stepButton(R.id.aurora_slower, steps != null && steps.slower());
        stepButton(R.id.aurora_faster, steps != null && steps.faster());
        stepButton(R.id.aurora_lower, steps != null && steps.lower());
        stepButton(R.id.aurora_higher, steps != null && steps.higher());
    }

    private void configure(Machine machine, String source) {
        boolean metricsTread = machine == Machine.AURORA && AfferFree.METRICS_SERVICE.equals(source);
        boolean readOnly = machine == Machine.FLATIRON || machine == Machine.AURORA
                || (machine == Machine.TREAD && bike != null && bike.readOnlyTread());
        boolean direct = machine == Machine.AURORA && AfferFree.AURORA_USB.equals(source);
        boolean stock = machine == Machine.AURORA && AfferFree.AURORA_STOCK.equals(source);
        boolean liveAurora = metricsTread || direct || stock;
        AuroraAdjustments.Controls steps = direct || stock ? AuroraAdjustments.controls(direct) : null;
        boolean localSteps = steps != null;
        boolean availabilityChanged = (displayedSteps != null) != localSteps;
        if (displayedSteps != null && (!localSteps || direct != displayedUsbControls
                || (displayedSteps.pinReady() && !steps.pinReady()))) AuroraAdjustments.dismiss(this);
        renderSteps(steps);
        boolean usbControls = direct && steps != null;
        if (displayed == machine && source.equals(displayedSource) && readOnly == displayedReadOnly
                && !availabilityChanged && usbControls == displayedUsbControls) return;
        if (callbackCheck != null) callbackCheck.cancel(true);
        displayedReadOnly = readOnly;
        checkCallback.setVisibility(ControllerProbe.action(machine) == null || AfferFree.AURORA_USB.equals(source)
                ? View.GONE : View.VISIBLE);
        checkCallback.setEnabled(true);
        displayedUsbControls = usbControls;
        ((Button) findViewById(R.id.aurora_adjust)).setText(usbControls ? R.string.aurora_pin : R.string.aurora_adjust);
        findViewById(R.id.aurora_adjust).setVisibility(localSteps ? View.VISIBLE : View.GONE);
        displayed = machine;
        displayedSource = source;
        boolean tread = machine == Machine.TREAD || liveAurora;
        boolean controls = machine == Machine.PLUS || (tread && !readOnly);
        if (controls && (selected.tread != null) != tread) select(tread ? Action.GRADE : Action.RESISTANCE);
        readings.setVisibility(machine == Machine.NONE || (machine.diagnosticsOnly() && !liveAurora) ? View.GONE : View.VISIBLE);
        metricsTitle.setVisibility(readings.getVisibility());
        firstLabel.setText(tread ? R.string.speed_label : R.string.power);
        secondLabel.setText(tread ? R.string.grade_label : R.string.rpm);
        thirdLabel.setText(metricsTread ? R.string.metrics_updates :
                liveAurora ? R.string.speed_target : tread ? R.string.key_label : R.string.resistance);
        controller.setText(switch (machine) {
            case NONE -> R.string.equipment;
            case PLUS -> R.string.usb_id;
            case BIKE -> switch (source) {
                case AfferFree.SENSOR_DATA -> R.string.bike_sensor;
                case AfferFree.METRICS_SERVICE -> R.string.bike_metrics;
                default -> R.string.bike_usb;
            };
            case TREAD -> R.string.tread_usb;
            case AURORA -> R.string.aurora;
            case CAESAR -> R.string.caesar;
            case PHOENIX -> R.string.phoenix;
            case V3 -> R.string.v3;
            case UNSUPPORTED -> R.string.unsupported;
            case FLATIRON -> R.string.flatiron;
        });
        actionTitle.setText(switch (machine) {
            case NONE -> R.string.connection_title;
            case PLUS -> R.string.control;
            case BIKE -> R.string.manual_title;
            case TREAD -> readOnly ? R.string.reader_title : R.string.tread_control;
            case FLATIRON -> R.string.reader_title;
            case AURORA -> localSteps ? R.string.tread_control : liveAurora ? R.string.reader_title : R.string.diagnostic_title;
            default -> R.string.diagnostic_title;
        });
        actions.setVisibility(controls ? View.VISIBLE : View.GONE);
        actionHint.setVisibility(controls ? View.GONE : View.VISIBLE);
        actionHint.setText(usbControls ? R.string.aurora_pin_hint : localSteps ? R.string.aurora_step_hint
                : machine == Machine.AURORA ? R.string.aurora_hint
                : machine.diagnosticsOnly() ? R.string.diagnostic_hint
                : readOnly ? R.string.reader_hint : machine == Machine.BIKE ? R.string.manual_hint : R.string.waiting_hint);
    }

    private static String decimal(int tenths) {
        return BigDecimal.valueOf(tenths, 1).toPlainString();
    }

    private static String reading(String text) {
        return text == null || text.isEmpty() ? "—" : text;
    }

    private void render() {
        Machine machine = bike == null ? Machine.NONE : bike.machine();
        render(machine,
                bike == null ? getString(R.string.waiting) : bike.message(),
                machine == Machine.PLUS ? bike.snapshot() : null,
                machine == Machine.BIKE ? bike.bike() : null,
                machine == Machine.TREAD ? bike.tread() : null);
    }

    private void render(Machine machine, String message, BikeStatus s, V1Status v, TreadParcel t) {
        AuroraReader.Sample aurora = machine == Machine.AURORA && bike != null ? bike.aurora() : null;
        TreadMetrics metrics = machine == Machine.AURORA && bike != null ? bike.treadMetrics() : null;
        if (machine.diagnosticsOnly() && displayed == machine && aurora == displayedAurora && metrics == displayedMetrics) {
            if (!message.contentEquals(state.getText())) state.setText(message);
            return;
        }
        displayedAurora = aurora;
        displayedMetrics = metrics;
        FlatironSession.Status flat = machine == Machine.FLATIRON && bike != null ? bike.flatiron() : null;
        String source = metrics != null ? AfferFree.METRICS_SERVICE : aurora != null ? aurora.source()
                : machine == Machine.BIKE && bike != null ? bike.bikeSource() : AfferFree.USB;
        configure(machine, source);
        boolean live = s != null || t != null || v != null || flat != null || aurora != null || metrics != null;
        send.setEnabled(!displayedReadOnly && !sending && (s != null || t != null));
        send.setAlpha(send.isEnabled() ? 1f : 0.45f);
        state.setText(message);
        state.setTextColor(live ? 0xffc2f861 : 0xffffd08c);
        if (metrics != null) {
            firstLabel.setText(metrics.speedUnit().isEmpty() ? R.string.metrics_raw_speed : R.string.speed_label);
            secondLabel.setText(metrics.inclineUnit().isEmpty() ? R.string.metrics_raw_grade : R.string.grade_label);
            watts.setText(getString(R.string.metrics_value, metrics.speedUnit().isEmpty() ? metrics.speed() : metrics.mph()));
            rpm.setText(getString(R.string.metrics_value, metrics.incline()));
            resistance.setText(getString(R.string.metrics_count, metrics.updates()));
            hint.setText(metrics.hasUnits() ? R.string.tread_metrics_live : R.string.tread_metrics_raw);
            details.setText(metrics.summary());
            return;
        }
        if (aurora != null) {
            ControllerCallback.Aurora frame = aurora.frame();
            watts.setText(decimal(frame.speed()));
            rpm.setText(decimal(frame.grade()));
            resistance.setText(decimal(frame.targetSpeed()));
            if (aurora.usb() != null) {
                hint.setText(getString(R.string.aurora_usb, decimal(frame.targetGrade())));
                details.setText(aurora.summary());
                return;
            }
            hint.setText(R.string.aurora_live);
            details.setText(getString(R.string.aurora_details, decimal(frame.targetGrade()),
                    frame.speed(), frame.grade(), frame.unit(), frame.version()));
            return;
        }
        if (machine.diagnosticsOnly()) {
            hint.setText(machine == Machine.AURORA ? R.string.aurora_status : R.string.diagnostic_status);
            details.setText(R.string.checking);
            writes.execute(() -> {
                String report = ControllerDiagnostics.snapshot(getApplicationContext(), machine);
                ui.post(() -> {
                    if (!isDestroyed() && displayed == machine && displayedAurora == null && displayedMetrics == null) details.setText(report);
                });
            });
            return;
        }
        hint.setText(AfferFree.METRICS_SERVICE.equals(source) ? getString(R.string.metrics_hint)
                : AfferFree.SENSOR_DATA.equals(source) ? getString(R.string.sensor_hint)
                : !live ? getString(R.string.connection)
                : s != null ? getString(R.string.online, s.firmware, s.formatV2 ? "V2" : "Legacy")
                : getString(R.string.direct_usb));
        if (t != null) {
            watts.setText(decimal(t.value(TreadParcel.SPEED)));
            rpm.setText(decimal(t.value(TreadParcel.INCLINE)));
            resistance.setText(switch (t.value(TreadParcel.KEY)) {
                case 0 -> getString(R.string.key_out);
                case 1 -> getString(R.string.key_in);
                default -> "—";
            });
            String lock = getString(t.value(TreadParcel.STATUS) < 0 ? R.string.lock_unknown
                    : t.value(TreadParcel.LOCK) == 0 ? R.string.unlocked : R.string.locked);
            details.setText(getString(R.string.tread_details, decimal(t.value(TreadParcel.TARGET_SPEED)),
                    decimal(t.value(TreadParcel.TARGET_INCLINE)), lock, t.value(TreadParcel.RPM),
                    t.value(TreadParcel.STATE), reading(t.firmware())));
        } else if (flat != null) {
            watts.setText(Integer.toString(flat.watts));
            rpm.setText(Integer.toString(flat.rpm));
            resistance.setText(Integer.toString(flat.resistance));
            details.setText(getString(R.string.flatiron_details, flat.brakePosition, flat.systemState));
        } else if (v != null) {
            watts.setText(getString(R.string.number, Math.round(v.watts())));
            rpm.setText(getString(R.string.number, v.rpm));
            resistance.setText(getString(R.string.number, v.resistance));
            details.setText(getString(R.string.bike_details,
                    v.adc < 0 ? "—" : Integer.toString(v.adc), v.resistance, reading(v.firmware)));
        } else {
            watts.setText(s == null ? "—" : Long.toString(Math.round(s.watts())));
            rpm.setText(s == null ? "—" : Integer.toString(s.rpm));
            resistance.setText(s == null ? "—" : Integer.toString(s.resistance));
            details.setText(s != null ? getString(R.string.details, s.target, s.position, s.load,
                    s.powerMode == 0 ? "Off" : s.targetWatts == null ? "—" : s.targetWatts + " W", s.system, s.errors) : getString(R.string.no_data));
        }
    }

    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // A user leaving and returning counts as an explicit visit. A service rebind, screen
        // rotation or display sleep during the automatic entry does not.
        automaticAttachment = false;
    }

    @Override protected void onStart() {
        super.onStart();
        suppressThisVisit = automaticAttachment;
        BikeService.start(this);
        bound = bindService(new Intent(this, BikeService.class), this, BIND_AUTO_CREATE);
        refresh.run();
    }

    @Override public void onServiceConnected(ComponentName name, IBinder service) {
        bike = (BikeService) ((BikeBinder) service).bike;
        if (!suppressThisVisit) bike.dashboard(true);
    }

    @Override public void onServiceDisconnected(ComponentName name) { bike = null; }

    @Override protected void onStop() {
        AuroraAdjustments.dismiss(this);
        if (bike != null) bike.dashboard(false);
        ui.removeCallbacks(refresh);
        if (callbackCheck != null) callbackCheck.cancel(true);
        displayed = null;
        if (bound) unbindService(this);
        bike = null;
        super.onStop();
    }

    @Override protected void onDestroy() {
        writes.shutdownNow();
        super.onDestroy();
    }
}
