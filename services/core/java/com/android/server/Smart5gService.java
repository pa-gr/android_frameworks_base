/*
 * Copyright (C) 2023 ArrowOS
 * Copyright (C) 2026 Paranoid Android
 *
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

package com.android.server;

import static android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED;
import static android.provider.Settings.Global.MOBILE_DATA;
import static android.provider.Settings.System.SMART_5G;
import static android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID;
import static android.telephony.TelephonyManager.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED;
import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TetheringManager;
import android.os.Handler;
import android.os.HandlerExecutor;
import android.os.PowerManager;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Slog;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/* Not smart enough yet, but we're getting there */
public class Smart5gService extends SystemService {

    private static final String TAG = "Smart5gService";
    private static final boolean DEBUG = true;

    private static final long POST_CALL_GUARD_MS = 4_000;

    private static final NetworkRequest INTERNET_NETWORK_REQUEST =
            new NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build();

    private static final int CALL_STATE_UNINITIALIZED = -1;

    private final Context mContext;
    private final ServiceThread mHandlerThread;
    private final Handler mHandler;
    private final Executor mHandlerExecutor;
    private final Map<Integer, CallStateCallback> mCallStateCallbacks = new HashMap<>();

    private TelephonyManager mTelephonyManager;
    private SubscriptionManager mSubManager;
    private ConnectivityManager mConnectivityManager;
    private TetheringManager mTetheringManager;
    private PowerManager mPowerManager;

    private boolean mIsOnMobileData, mIsPowerSaveMode;
    private boolean mIsTetheringActive;
    private int[] mActiveSubIds = new int[0];
    private int mDefaultDataSubId = INVALID_SUBSCRIPTION_ID;
    private boolean mIsPostCallGuardActive;

    private final Runnable mPostCallGuardRunnable = () -> {
        mIsPostCallGuardActive = false;
        dlog("Post-call guard ended");
        update();
    };

    private final ContentObserver mSettingObserver;

    private final BroadcastReceiver mIntentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            dlog("received intent: " + action);
            switch (action) {
                case ACTION_POWER_SAVE_MODE_CHANGED:
                    final boolean on = mPowerManager.isPowerSaveMode();
                    if (on != mIsPowerSaveMode) {
                        mIsPowerSaveMode = on;
                        dlog("power save mode changed, new: " + on);
                        update();
                    }
                    break;
                case ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED:
                    final int subId = mSubManager.getDefaultDataSubscriptionId();
                    if (subId != mDefaultDataSubId) {
                        mDefaultDataSubId = subId;
                        dlog("dds changed, new: " + subId);
                        update();
                    }
                    break;
                default:
                    Slog.e(TAG, "Unhandled intent: " + action);
            }
        }
    };

    private final ConnectivityManager.NetworkCallback mNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
        Map<Network, NetworkCapabilities> mNetworkCaps = new HashMap<>();

        @Override
        public void onLost(Network network) {
            dlog("NetworkCallback: onLost");
            mNetworkCaps.remove(network);
            refresh();
        }

        @Override
        public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            dlog("NetworkCallback: onCapabilitiesChanged");
            mNetworkCaps.put(network, caps);
            refresh();
        }

        private void refresh() {
            final boolean isInternetConnected = !mNetworkCaps.isEmpty();
            final boolean isMobileDataActive = mNetworkCaps.values().stream()
                    .anyMatch(nc -> nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR));
            dlog("NetworkCallback: isInternetConnected:" + isInternetConnected
                    + " isMobileDataActive:" + isMobileDataActive);
            final boolean isOnMobileData = isMobileDataActive || !isInternetConnected;
            if (isOnMobileData != mIsOnMobileData) {
                mIsOnMobileData = isOnMobileData;
                update();
            }
        }
    };

    private final TetheringManager.TetheringEventCallback mTetheringEventCallback =
            new TetheringManager.TetheringEventCallback() {
        @Override
        public void onTetheredInterfacesChanged(List<String> interfaces) {
            final boolean active = !interfaces.isEmpty();
            if (active != mIsTetheringActive) {
                mIsTetheringActive = active;
                dlog("Tethering active: " + active);
                update();
            }
        }
    };

    private final SubscriptionManager.OnSubscriptionsChangedListener mSubListener =
            new SubscriptionManager.OnSubscriptionsChangedListener() {
        @Override
        public void onSubscriptionsChanged() {
            dlog("onSubscriptionsChanged");
            final int[] subs = mSubManager.getActiveSubscriptionIdList();
            if (!Arrays.equals(subs, mActiveSubIds)) {
                dlog("active subs changed, was: " + Arrays.toString(mActiveSubIds)
                        + ", now: " + Arrays.toString(subs));
                // re-register content observers
                unregisterCallStateCallbacks();
                mContext.getContentResolver().unregisterContentObserver(mSettingObserver);
                for (int subId : subs) {
                    dlog("registering content observer for subId " + subId);
                    mContext.getContentResolver().registerContentObserver(
                            Settings.System.getUriFor(SMART_5G + subId), false, mSettingObserver);
                    mContext.getContentResolver().registerContentObserver(
                            Settings.Global.getUriFor(MOBILE_DATA + subId), false, mSettingObserver);
                    registerCallStateCallback(subId);
                }
                mActiveSubIds = subs;
                update();
            }
        }
    };

    public Smart5gService(Context context) {
        super(context);
        mContext = context;
        mHandlerThread = new ServiceThread(TAG, Process.THREAD_PRIORITY_BACKGROUND, false);
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
        mHandlerExecutor = new HandlerExecutor(mHandler);
        mSettingObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                dlog("SettingObserver: onChange");
                update();
            }
        };
    }

    @Override
    public void onStart() {
        Slog.v(TAG, "Starting Smart5gService");
        publishLocalService(Smart5gService.class, this);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == SystemService.PHASE_SYSTEM_SERVICES_READY) {
            mHandler.post(() -> {
                dlog("onBootPhase PHASE_SYSTEM_SERVICES_READY");
                mTelephonyManager = mContext.getSystemService(TelephonyManager.class);
                mSubManager = mContext.getSystemService(SubscriptionManager.class);
                mConnectivityManager = mContext.getSystemService(ConnectivityManager.class);
                mTetheringManager = mContext.getSystemService(TetheringManager.class);
                mPowerManager = mContext.getSystemService(PowerManager.class);
            });
        } else if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            mHandler.post(() -> {
                dlog("onBootPhase PHASE_BOOT_COMPLETED");
                mIsPowerSaveMode = mPowerManager.isPowerSaveMode();
                mDefaultDataSubId = mSubManager.getDefaultDataSubscriptionId();
                final IntentFilter filter = new IntentFilter(ACTION_POWER_SAVE_MODE_CHANGED);
                filter.addAction(ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED);
                mContext.registerReceiver(mIntentReceiver, filter, null, mHandler);
                mConnectivityManager.registerNetworkCallback(
                        INTERNET_NETWORK_REQUEST, mNetworkCallback, mHandler);
                mSubManager.addOnSubscriptionsChangedListener(mHandlerExecutor, mSubListener);
                if (mTetheringManager != null) {
                    mTetheringManager.registerTetheringEventCallback(
                            mHandlerExecutor, mTetheringEventCallback);
                }
            });
        }
    }

    private void registerCallStateCallback(int subId) {
        try {
            final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(subId);
            final CallStateCallback callback = new CallStateCallback(subId, tm);
            mCallStateCallbacks.put(subId, callback);
            tm.registerTelephonyCallback(mHandlerExecutor, callback);
        } catch (SecurityException | IllegalStateException | NullPointerException e) {
            Slog.w(TAG, "Unable to monitor call state for subId " + subId, e);
        }
    }

    private void unregisterCallStateCallbacks() {
        for (CallStateCallback callback : mCallStateCallbacks.values()) {
            try {
                callback.mTelephonyManager.unregisterTelephonyCallback(callback);
            } catch (SecurityException | IllegalStateException | NullPointerException e) {
                Slog.w(TAG, "Unable to unregister call state callback", e);
            }
        }
        mCallStateCallbacks.clear();
    }

    private boolean isEnabled(int subId) {
        return Settings.System.getIntForUser(mContext.getContentResolver(), SMART_5G + subId, 0,
                UserHandle.USER_CURRENT) == 1;
    }

    private boolean isMobileDataEnabled(int subId) {
        return Settings.Global.getInt(mContext.getContentResolver(), MOBILE_DATA + subId, 1) == 1;
    }

    private void update() {
        if (mActiveSubIds == null || mActiveSubIds.length == 0) {
            dlog("update: return, no active subs!");
            return;
        }
        if (hasActiveOrUninitializedCall() || mIsPostCallGuardActive) {
            dlog("Holding radio policy for call state");
            return;
        }
        for (int subId : mActiveSubIds) {
            try {
                final TelephonyManager tm = mTelephonyManager.createForSubscriptionId(subId);
                if ((tm.getSupportedRadioAccessFamily()
                        & TelephonyManager.NETWORK_TYPE_BITMASK_NR) == 0) {
                    continue;
                }
                long allowedNetworkTypes = tm.getAllowedNetworkTypesForReason(
                        ALLOWED_NETWORK_TYPES_REASON_POWER);
                final boolean is5gAllowed = (allowedNetworkTypes
                        & TelephonyManager.NETWORK_TYPE_BITMASK_NR) != 0;
                final boolean shouldDisable = shouldDisable5g(subId);
                dlog("update: subId=" + subId + " is5gAllowed=" + is5gAllowed
                        + " shouldDisable=" + shouldDisable);
                if (shouldDisable && is5gAllowed) {
                    allowedNetworkTypes &= ~TelephonyManager.NETWORK_TYPE_BITMASK_NR;
                } else if (!shouldDisable && !is5gAllowed) {
                    allowedNetworkTypes |= TelephonyManager.NETWORK_TYPE_BITMASK_NR;
                } else {
                    continue;
                }
                tm.setAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_POWER,
                        allowedNetworkTypes);
            } catch (SecurityException | IllegalStateException | NullPointerException e) {
                Slog.w(TAG, "Unable to update 5G policy for subId " + subId, e);
            }
        }
    }

    private boolean shouldDisable5g(int subId) {
        if (!isEnabled(subId)) {
            dlog("shouldDisable5g: smart 5g is disabled for subId " + subId);
            return false;
        } else if (!isMobileDataEnabled(subId)) {
            dlog("shouldDisable5g: mobile data is disabled for subId " + subId);
            return true;
        }
        if (mIsTetheringActive && subId == mDefaultDataSubId) {
            return false;
        }
        dlog("shouldDisable5g: subId=" + subId + " mIsPowerSaveMode=" + mIsPowerSaveMode
                + " mIsOnMobileData=" + mIsOnMobileData + " mDefaultDataSubId="
                + mDefaultDataSubId);
        return mIsPowerSaveMode // battery saver mode
                || !mIsOnMobileData // we aren't on mobile data
                // this isn't the default data sim
                || (mDefaultDataSubId != INVALID_SUBSCRIPTION_ID && subId != mDefaultDataSubId);
    }

    private boolean hasActiveOrUninitializedCall() {
        for (int subId : mActiveSubIds) {
            final CallStateCallback callback = mCallStateCallbacks.get(subId);
            if (callback == null || callback.mCallState != TelephonyManager.CALL_STATE_IDLE) {
                return true;
            }
        }
        return false;
    }

    private boolean hasActiveCall() {
        for (CallStateCallback callback : mCallStateCallbacks.values()) {
            if (callback.mCallState != CALL_STATE_UNINITIALIZED
                    && callback.mCallState != TelephonyManager.CALL_STATE_IDLE) {
                return true;
            }
        }
        return false;
    }

    private void startPostCallGuard() {
        mHandler.removeCallbacks(mPostCallGuardRunnable);
        mIsPostCallGuardActive = true;
        mHandler.postDelayed(mPostCallGuardRunnable, POST_CALL_GUARD_MS);
        dlog("Post-call guard started");
    }

    private void cancelPostCallGuard() {
        mHandler.removeCallbacks(mPostCallGuardRunnable);
        mIsPostCallGuardActive = false;
    }

    private final class CallStateCallback extends TelephonyCallback implements
            TelephonyCallback.CallStateListener, TelephonyCallback.DataEnabledListener {
        private final int mSubId;
        private final TelephonyManager mTelephonyManager;
        private int mCallState = CALL_STATE_UNINITIALIZED;

        CallStateCallback(int subId, TelephonyManager telephonyManager) {
            mSubId = subId;
            mTelephonyManager = telephonyManager;
        }

        @Override
        public void onCallStateChanged(int state) {
            if (state != mCallState) {
                final boolean wasActiveCall = hasActiveCall();
                mCallState = state;
                dlog("Call state changed for subId " + mSubId + ": " + state);
                final boolean isActiveCall = hasActiveCall();
                if (wasActiveCall && !isActiveCall) {
                    startPostCallGuard();
                } else if (isActiveCall) {
                    cancelPostCallGuard();
                }
                update();
            }
        }

        @Override
        public void onDataEnabledChanged(boolean enabled, int reason) {
            dlog("Data enabled changed for subId " + mSubId + ": " + enabled);
            update();
        }
    }

    private static void dlog(String msg) {
        if (DEBUG) Slog.d(TAG, msg);
    }
}
