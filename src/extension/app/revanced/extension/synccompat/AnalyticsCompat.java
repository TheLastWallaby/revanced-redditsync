package app.revanced.extension.synccompat;

import android.content.Context;
import android.content.SharedPreferences;

public final class AnalyticsCompat {
    private AnalyticsCompat() {}

    /** Mirror the two flags written by measurement's API before Firebase initializes. */
    public static void disable(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(
                "com.google.android.gms.measurement.prefs", Context.MODE_PRIVATE);
        if (prefs.getBoolean("measurement_enabled", true)
                || prefs.getBoolean("measurement_enabled_from_api", true)) {
            prefs.edit().putBoolean("measurement_enabled", false)
                    .putBoolean("measurement_enabled_from_api", false).apply();
        }
    }
}
