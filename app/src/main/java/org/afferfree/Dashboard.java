package org.afferfree;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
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

import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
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
        POSITION("Stepper position", Control.POSITION),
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
    private boolean bound, sending, displayedSensor;
    private Action selected;
    private Button command, send, speedDown, speedUp, gradeDown, gradeUp;
    private EditText value;
    private TextView range, state, hint, watts, rpm, resistance, details;
    private TextView firstLabel, secondLabel, thirdLabel, controller, actionTitle, actionHint;
    private View actions, readings, metricsTitle;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.dashboard);
        View screen = findViewById(R.id.screen);
        screen.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        command = findViewById(R.id.command);
        send = findViewById(R.id.send);
        speedDown = findViewById(R.id.speed_down);
        speedUp = findViewById(R.id.speed_up);
        gradeDown = findViewById(R.id.grade_down);
        gradeUp = findViewById(R.id.grade_up);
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
        speedDown.setOnClickListener(v -> step(Prism.Control.SPEED, -10));
        speedUp.setOnClickListener(v -> step(Prism.Control.SPEED, 10));
        gradeDown.setOnClickListener(v -> step(Prism.Control.INCLINE, -5));
        gradeUp.setOnClickListener(v -> step(Prism.Control.INCLINE, 5));
    }

    /** Quick test buttons beside the Tread readings: speed ±1 mph, incline ±0.5%. */
    private void step(Prism.Control control, int deltaTenths) {
        BikeService controller = bike;
        TreadParcel t = controller == null ? null : controller.tread();
        if (t == null) return;
        boolean speed = control == Prism.Control.SPEED;
        int current = t.value(speed ? TreadParcel.TARGET_SPEED : TreadParcel.TARGET_INCLINE);
        int maximum = t.value(speed ? TreadParcel.MAX_SPEED : TreadParcel.MAX_INCLINE);
        int limit = maximum > 0 ? maximum : 125;
        int target = current + deltaTenths;
        target = speed ? Math.max(5, Math.min(limit, target)) : Math.max(0, Math.min(limit, target));
        if (target == current) return;
        final int targetTenths = target;
        String label = getString(speed ? R.string.speed_label : R.string.grade_label);
        writes.execute(() -> {
            String result;
            try {
                controller.adjust(control, targetTenths);
                result = getString(R.string.sent, label);
            } catch (IllegalStateException | IllegalArgumentException e) {
                result = e.getMessage();
            }
            String feedback = result;
            ui.post(() -> {
                if (!isDestroyed()) Toast.makeText(this, feedback, Toast.LENGTH_SHORT).show();
            });
        });
    }

    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString("command", selected.name());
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

    private void configure(Machine machine, boolean sensor) {
        if (displayed == machine && displayedSensor == sensor) return;
        displayed = machine;
        displayedSensor = sensor;
        boolean tread = machine == Machine.TREAD;
        boolean controls = machine == Machine.PLUS || tread;
        if (controls && (selected.tread != null) != tread) select(tread ? Action.GRADE : Action.RESISTANCE);
        readings.setVisibility(machine == Machine.NONE ? View.GONE : View.VISIBLE);
        metricsTitle.setVisibility(readings.getVisibility());
        for (Button b : new Button[] {speedDown, speedUp, gradeDown, gradeUp})
            b.setVisibility(tread ? View.VISIBLE : View.GONE);
        firstLabel.setText(tread ? R.string.speed_label : R.string.power);
        secondLabel.setText(tread ? R.string.grade_label : R.string.rpm);
        thirdLabel.setText(tread ? R.string.key_label : R.string.resistance);
        controller.setText(switch (machine) {
            case NONE -> R.string.equipment;
            case PLUS -> R.string.usb_id;
            case BIKE -> sensor ? R.string.bike_sensor : R.string.bike_usb;
            case TREAD -> R.string.tread_usb;
        });
        actionTitle.setText(switch (machine) {
            case NONE -> R.string.connection_title;
            case PLUS -> R.string.control;
            case BIKE -> R.string.manual_title;
            case TREAD -> R.string.tread_control;
        });
        actions.setVisibility(controls ? View.VISIBLE : View.GONE);
        actionHint.setVisibility(controls ? View.GONE : View.VISIBLE);
        actionHint.setText(machine == Machine.BIKE ? R.string.manual_hint : R.string.waiting_hint);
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
        boolean sensor = machine == Machine.BIKE && bike != null && bike.usesSensorData();
        configure(machine, sensor);
        boolean live = s != null || t != null || v != null;
        send.setEnabled(!sending && (s != null || t != null));
        send.setAlpha(send.isEnabled() ? 1f : 0.45f);
        state.setText(message);
        state.setTextColor(live ? 0xffc2f861 : 0xffffd08c);
        hint.setText(sensor ? getString(R.string.sensor_hint)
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
            String lock = getString(bike == null || !bike.supports(Prism.SLEEP_LOCK) ? R.string.lock_unknown
                    : t.value(TreadParcel.LOCK) == 0 ? R.string.unlocked : R.string.locked);
            details.setText(getString(R.string.tread_details, decimal(t.value(TreadParcel.TARGET_SPEED)),
                    decimal(t.value(TreadParcel.TARGET_INCLINE)), lock, t.value(TreadParcel.RPM),
                    t.value(TreadParcel.STATE), reading(t.firmware())));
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
                    s.powerMode == 0 ? "Off" : s.setPoint + " W", s.system, s.errors) : getString(R.string.no_data));
        }
    }

    @Override protected void onStart() {
        super.onStart();
        BikeService.start(this);
        bound = bindService(new Intent(this, BikeService.class), this, BIND_AUTO_CREATE);
        refresh.run();
    }

    @Override public void onServiceConnected(ComponentName name, IBinder service) {
        bike = (BikeService) ((BikeBinder) service).bike;
    }

    @Override public void onServiceDisconnected(ComponentName name) { bike = null; }

    @Override protected void onStop() {
        ui.removeCallbacks(refresh);
        if (bound) unbindService(this);
        bike = null;
        super.onStop();
    }

    @Override protected void onDestroy() {
        writes.shutdownNow();
        super.onDestroy();
    }
}
