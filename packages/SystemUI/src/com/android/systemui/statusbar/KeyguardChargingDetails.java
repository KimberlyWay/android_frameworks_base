/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar;

import android.annotation.Nullable;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;

import com.android.systemui.res.R;
import com.android.systemui.util.concurrency.DelayableExecutor;

import java.text.NumberFormat;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Real charging power and battery temperature for the lock screen charging indication.
 *
 * The power is what actually goes into the battery (measured current * battery voltage), not the
 * rating advertised by the charger. All methods must be called on the main thread.
 */
class KeyguardChargingDetails {

    private static final long REFRESH_INTERVAL_MS = 3000;

    private final Context mContext;
    private final DelayableExecutor mMainExecutor;
    private final Executor mBackgroundExecutor;
    /** Whether the lock screen is in front of the user, i.e. values should be kept live. */
    private final BooleanSupplier mIsLive;
    private final Runnable mOnChanged;

    private boolean mCharging;
    private boolean mReading;
    @Nullable private Runnable mCancelNextRead;
    @Nullable private String mText;

    KeyguardChargingDetails(Context context, DelayableExecutor mainExecutor,
            Executor backgroundExecutor, BooleanSupplier isLive, Runnable onChanged) {
        mContext = context;
        mMainExecutor = mainExecutor;
        mBackgroundExecutor = backgroundExecutor;
        mIsLive = isLive;
        mOnChanged = onChanged;
    }

    /** Text to show, or null when not charging or disabled in settings. */
    @Nullable
    String getText() {
        return mText;
    }

    /** Re-reads the values, and keeps doing so for as long as the lock screen is live. */
    void refresh(boolean charging) {
        mCharging = charging;
        if (mCancelNextRead != null) {
            mCancelNextRead.run();
            mCancelNextRead = null;
        }
        if (!charging) {
            mText = null;
        } else if (!mReading) {
            read();
        }
    }

    private void read() {
        mReading = true;
        mBackgroundExecutor.execute(() -> {
            final String text = readText();
            mMainExecutor.execute(() -> onRead(text));
        });
    }

    private void onRead(@Nullable String text) {
        mReading = false;
        if (!mCharging) {
            return;
        }
        if (!TextUtils.equals(mText, text)) {
            mText = text;
            mOnChanged.run();
        }
        if (text != null && mIsLive.getAsBoolean()) {
            mCancelNextRead = mMainExecutor.executeDelayed(() -> {
                mCancelNextRead = null;
                if (mCharging && mIsLive.getAsBoolean()) {
                    read();
                }
            }, REFRESH_INTERVAL_MS);
        }
    }

    @Nullable
    private String readText() {
        if (Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.LOCKSCREEN_BATTERY_INFO, 1, UserHandle.USER_CURRENT) == 0) {
            return null;
        }
        final Intent battery = mContext.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        final BatteryManager batteryManager = mContext.getSystemService(BatteryManager.class);
        if (battery == null || batteryManager == null) {
            return null;
        }

        final NumberFormat format = NumberFormat.getInstance();
        format.setMaximumFractionDigits(0);
        final String temperature = format.format(
                battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f);

        // The qcom fuel gauge reports a negative current while the battery is being charged. A
        // positive one means that the device draws more than the charger gives: no power to show.
        final int microAmps = batteryManager.getIntProperty(
                BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        final int milliVolts = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        final double watts = microAmps == Integer.MIN_VALUE
                ? 0 : -(double) microAmps * milliVolts / 1e9;
        if (watts < 0.1) {
            return mContext.getString(R.string.keyguard_charging_details_temperature, temperature);
        }
        if (watts < 10) {
            format.setMinimumFractionDigits(1);
            format.setMaximumFractionDigits(1);
        }
        return mContext.getString(R.string.keyguard_charging_details, format.format(watts),
                temperature);
    }
}
