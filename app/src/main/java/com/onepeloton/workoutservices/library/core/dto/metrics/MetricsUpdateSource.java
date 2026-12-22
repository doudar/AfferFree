package com.onepeloton.workoutservices.library.core.dto.metrics;

import android.os.Parcel;
import android.os.Parcelable;

import java.util.function.IntFunction;
import java.util.function.Supplier;

/** The source tag travels beside the metrics. Older Android versions inflate the entire Bundle,
 * so these wire names and the single marker word must be available even when the tag is unused. */
public abstract class MetricsUpdateSource implements Parcelable {
    private MetricsUpdateSource() {}

    @Override public final int describeContents() { return 0; }
    @Override public final void writeToParcel(Parcel dest, int flags) { dest.writeInt(1); }

    private static <T> Creator<T> creator(Supplier<T> value, IntFunction<T[]> array) {
        return new Creator<>() {
            @Override public T createFromParcel(Parcel in) {
                in.readInt();
                return value.get();
            }
            @Override public T[] newArray(int size) { return array.apply(size); }
        };
    }

    public static final class Hardware extends MetricsUpdateSource {
        public static final Creator<Hardware> CREATOR = creator(Hardware::new, Hardware[]::new);
    }
    public static final class App extends MetricsUpdateSource {
        public static final Creator<App> CREATOR = creator(App::new, App[]::new);
    }
    public static final class Unknown extends MetricsUpdateSource {
        public static final Creator<Unknown> CREATOR = creator(Unknown::new, Unknown[]::new);
    }
}
