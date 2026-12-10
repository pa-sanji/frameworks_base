/*
 * SPDX-FileCopyrightText: 2017-2025 The LineageOS project
 * SPDX-FileCopyrightText: 2025-2026 AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.statusbar;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.TrafficStats;
import android.os.Handler;
import android.os.Message;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.android.internal.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.stream.Stream;

public class NetworkTraffic extends FrameLayout {
    private static final String TAG = "NetworkTraffic";

    private static final boolean DEBUG = false;

    // This must match the interface prefix in Connectivity's clatd.c.
    private static final String CLAT_PREFIX = "v4-";

    private static final int MODE_DISABLED = 0;
    private static final int MODE_UPSTREAM_ONLY = 1;
    private static final int MODE_DOWNSTREAM_ONLY = 2;
    private static final int MODE_UPSTREAM_AND_DOWNSTREAM = 3;

    private static final int MESSAGE_TYPE_PERIODIC_REFRESH = 0;
    private static final int MESSAGE_TYPE_UPDATE_VIEW = 1;
    private static final int MESSAGE_TYPE_ADD_NETWORK = 2;
    private static final int MESSAGE_TYPE_REMOVE_NETWORK = 3;

    private static final int REFRESH_INTERVAL = 1000;

    private static final int UNITS_KILOBITS = 0;
    private static final int UNITS_MEGABITS = 1;
    private static final int UNITS_KILOBYTES = 2;
    private static final int UNITS_MEGABYTES = 3;
    private static final int UNITS_AUTOBYTES = 4;

    // Thresholds themselves are always defined in kbps
    private static final long AUTOHIDE_THRESHOLD_KILOBITS = 10;
    private static final long AUTOHIDE_THRESHOLD_MEGABITS = 100;
    private static final long AUTOHIDE_THRESHOLD_KILOBYTES = 8;
    private static final long AUTOHIDE_THRESHOLD_MEGABYTES = 80;

    private static final long KB = 1024L;
    private static final long MB = KB * 1024L;
    private static final long GB = MB * 1024L;

    private final TextView mSpeedNumber;
    private final TextView mSpeedUnit;
    private final Handler mTrafficHandler;
    private final SettingsObserver mObserver;

    private int mMode = MODE_DISABLED;
    private boolean mNetworkTrafficIsVisible;
    private long mTxBytesPerSec;
    private long mRxBytesPerSec;
    private long mLastTxBytes;
    private long mLastRxBytes;
    private long mLastUpdateTime;
    private boolean mAutoHide;
    private long mAutoHideThreshold;
    private int mUnits;
    private int mIconTint = Color.WHITE;
    private String mLastNumber = "";
    private String mLastUnit = "";

    // Network tracking related variables
    private final ConnectivityManager mConnectivityManager;
    private ConnectivityManager.NetworkCallback mNetworkCallback;
    private ConnectivityManager.NetworkCallback mDefaultNetworkCallback;

    private final HashMap<Network, LinkProperties> mLinkPropertiesMap = new HashMap<>();
    // Used to indicate that the set of sources contributing
    // to current stats have changed.
    private boolean mNetworksChanged = true;

    public NetworkTraffic(Context context) {
        this(context, null);
    }

    public NetworkTraffic(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public NetworkTraffic(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);

        final int widthPx = dpToPx(30f);
        final int paddingEndPx = dpToPx(2f);
        setMinimumWidth(widthPx);
        setPaddingRelative(0, 0, paddingEndPx, 0);

        final Typeface baseTypeface = Typeface.create(
                getResources().getString(R.string.config_headlineFontFamily), Typeface.NORMAL);
        final Typeface typeface = Typeface.create(baseTypeface, 700, false);

        mSpeedNumber = createStackedTextView(8.5f, typeface);
        FrameLayout.LayoutParams numLp = new FrameLayout.LayoutParams(
                widthPx - paddingEndPx, FrameLayout.LayoutParams.MATCH_PARENT);
        numLp.gravity = Gravity.CENTER_HORIZONTAL;
        numLp.bottomMargin = dpToPx(7f);
        addView(mSpeedNumber, numLp);

        mSpeedUnit = createStackedTextView(6.5f, typeface);
        FrameLayout.LayoutParams unitLp = new FrameLayout.LayoutParams(
                widthPx - paddingEndPx, FrameLayout.LayoutParams.MATCH_PARENT);
        unitLp.gravity = Gravity.CENTER_HORIZONTAL;
        unitLp.topMargin = dpToPx(8f);
        addView(mSpeedUnit, unitLp);

        mNetworkTrafficIsVisible = false;

        mConnectivityManager = mContext.getSystemService(ConnectivityManager.class);
        mTrafficHandler = new Handler(mContext.getMainLooper()) {
            @Override
            public void handleMessage(Message msg) {
                switch (msg.what) {
                    case MESSAGE_TYPE_PERIODIC_REFRESH:
                        recalculateStats();
                        displayStatsAndReschedule();
                        break;

                    case MESSAGE_TYPE_UPDATE_VIEW:
                        displayStatsAndReschedule();
                        break;

                    case MESSAGE_TYPE_ADD_NETWORK:
                        final LinkPropertiesHolder lph = (LinkPropertiesHolder) msg.obj;
                        mLinkPropertiesMap.put(lph.getNetwork(), lph.getLinkProperties());
                        mNetworksChanged = true;
                        break;

                    case MESSAGE_TYPE_REMOVE_NETWORK:
                        mLinkPropertiesMap.remove((Network) msg.obj);
                        mNetworksChanged = true;
                        break;
                }
            }

            private void recalculateStats() {
                final long now = SystemClock.elapsedRealtime();
                final long timeDelta = now - mLastUpdateTime; /* ms */
                if (timeDelta < REFRESH_INTERVAL * 0.9f) {
                    return;
                }
                // Sum tx and rx bytes from all sources of interest
                long txBytes = 0;
                long rxBytes = 0;
                // Add interface stats, including stats from Clat's IPv4 interface
                // (for applicable IPv6 networks). Stats are 0 if it doesn't exist.
                final String[] ifaces =
                        mLinkPropertiesMap.values()
                                .stream()
                                .map(link -> link.getInterfaceName())
                                .filter(iface -> iface != null)
                                .flatMap(iface -> Stream.of(iface, CLAT_PREFIX + iface))
                                .toArray(String[]::new);
                for (String iface : ifaces) {
                    final long ifaceTxBytes = TrafficStats.getTxBytes(iface);
                    final long ifaceRxBytes = TrafficStats.getRxBytes(iface);
                    if (DEBUG) {
                        Log.d(TAG,
                                "adding stats from interface " + iface + " txbytes " + ifaceTxBytes
                                        + " rxbytes " + ifaceRxBytes);
                    }
                    txBytes += ifaceTxBytes;
                    rxBytes += ifaceRxBytes;
                }

                final long txBytesDelta = txBytes - mLastTxBytes;
                final long rxBytesDelta = rxBytes - mLastRxBytes;

                if (!mNetworksChanged && timeDelta > 0 && txBytesDelta >= 0 && rxBytesDelta >= 0) {
                    mTxBytesPerSec = (txBytesDelta * 1000L) / timeDelta;
                    mRxBytesPerSec = (rxBytesDelta * 1000L) / timeDelta;
                } else if (mNetworksChanged) {
                    mTxBytesPerSec = 0;
                    mRxBytesPerSec = 0;
                    mNetworksChanged = false;
                }
                mLastTxBytes = txBytes;
                mLastRxBytes = rxBytes;
                mLastUpdateTime = now;
            }

            private void displayStatsAndReschedule() {
                final boolean enabled = mMode != MODE_DISABLED && isConnectionAvailable();
                final boolean showUpstream =
                        mMode == MODE_UPSTREAM_ONLY || mMode == MODE_UPSTREAM_AND_DOWNSTREAM;
                final boolean showDownstream =
                        mMode == MODE_DOWNSTREAM_ONLY || mMode == MODE_UPSTREAM_AND_DOWNSTREAM;
                final long txKbps = (mTxBytesPerSec * 8L) / 1000L;
                final long rxKbps = (mRxBytesPerSec * 8L) / 1000L;
                final boolean shouldHide = mAutoHide
                        && (!showUpstream || txKbps < mAutoHideThreshold)
                        && (!showDownstream || rxKbps < mAutoHideThreshold);

                if (!enabled || shouldHide) {
                    updateSpeedText("", "");
                    setVisibility(GONE);
                } else {
                    final long bytesPerSec;
                    if (showUpstream && showDownstream) {
                        bytesPerSec = mTxBytesPerSec + mRxBytesPerSec;
                    } else if (showUpstream) {
                        bytesPerSec = mTxBytesPerSec;
                    } else {
                        bytesPerSec = mRxBytesPerSec;
                    }
                    formatAndApplySpeed(bytesPerSec);
                    setVisibility(VISIBLE);
                }

                // Schedule periodic refresh
                mTrafficHandler.removeMessages(MESSAGE_TYPE_PERIODIC_REFRESH);
                if (enabled && mNetworkTrafficIsVisible) {
                    mTrafficHandler.sendEmptyMessageDelayed(
                            MESSAGE_TYPE_PERIODIC_REFRESH, REFRESH_INTERVAL);
                }
            }

            private void formatAndApplySpeed(long bytesPerSec) {
                final String number;
                final String unit;
                switch (mUnits) {
                    case UNITS_KILOBITS: {
                        long kbps = (bytesPerSec * 8L) / 1000L;
                        number = String.valueOf(kbps);
                        unit = mContext.getString(R.string.kilobitspersecond_short);
                        break;
                    }
                    case UNITS_MEGABITS: {
                        float mbps = (bytesPerSec * 8f) / 1000000f;
                        number = String.format("%.1f", mbps);
                        unit = mContext.getString(R.string.megabitspersecond_short);
                        break;
                    }
                    case UNITS_KILOBYTES: {
                        long divisor = KB;
                        int decimals = bytesPerSec < 10240L ? 2 : (bytesPerSec < 102400L ? 1 : 0);
                        number = formatDivision(bytesPerSec, divisor, decimals);
                        unit = mContext.getString(R.string.kilobytespersecond_short);
                        break;
                    }
                    case UNITS_MEGABYTES: {
                        int decimals = bytesPerSec < 10485760L ? 2 : (bytesPerSec < 104857600L ? 1 : 0);
                        number = formatDivision(bytesPerSec, MB, decimals);
                        unit = mContext.getString(R.string.megabytespersecond_short);
                        break;
                    }
                    case UNITS_AUTOBYTES:
                    default: {
                        final long divisor;
                        final int decimals;
                        if (bytesPerSec < 10240L) {
                            divisor = KB;
                            decimals = 2;
                            unit = mContext.getString(R.string.kilobytespersecond_short);
                        } else if (bytesPerSec < 102400L) {
                            divisor = KB;
                            decimals = 1;
                            unit = mContext.getString(R.string.kilobytespersecond_short);
                        } else if (bytesPerSec < 1024000L) {
                            divisor = KB;
                            decimals = 0;
                            unit = mContext.getString(R.string.kilobytespersecond_short);
                        } else if (bytesPerSec < 10485760L) {
                            divisor = MB;
                            decimals = 2;
                            unit = mContext.getString(R.string.megabytespersecond_short);
                        } else if (bytesPerSec < 104857600L) {
                            divisor = MB;
                            decimals = 1;
                            unit = mContext.getString(R.string.megabytespersecond_short);
                        } else if (bytesPerSec < 1048576000L) {
                            divisor = MB;
                            decimals = 0;
                            unit = mContext.getString(R.string.megabytespersecond_short);
                        } else {
                            divisor = GB;
                            decimals = 2;
                            unit = "GB/s";
                        }
                        number = formatDivision(bytesPerSec, divisor, decimals);
                        break;
                    }
                }
                updateSpeedText(number, unit);
            }
        };
        mObserver = new SettingsObserver(mTrafficHandler);
        updateSettings();
    }

    private TextView createStackedTextView(float textSizeDp, Typeface typeface) {
        TextView tv = new TextView(mContext);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, textSizeDp);
        tv.setTypeface(typeface);
        tv.setTextColor(mIconTint);
        tv.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        tv.setMaxLines(1);
        tv.setIncludeFontPadding(false);
        tv.setTextAlignment(TEXT_ALIGNMENT_VIEW_END);
        tv.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return tv;
    }

    private int dpToPx(float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics()));
    }

    private static String formatDivision(long number, long divisor, int decimals) {
        long whole = number / divisor;
        long remainder = number % divisor;
        StringBuilder builder = new StringBuilder().append(whole);
        if (decimals > 0) {
            builder.append('.');
            for (int i = 0; i < decimals; i++) {
                remainder *= 10L;
                builder.append(remainder / divisor);
                remainder %= divisor;
            }
        }
        return builder.toString();
    }

    private void updateSpeedText(String number, String unit) {
        if (!number.equals(mLastNumber)) {
            mLastNumber = number;
            mSpeedNumber.setText(number);
        }
        if (!unit.equals(mLastUnit)) {
            mLastUnit = unit;
            mSpeedUnit.setText(unit);
        }
    }

    private void unregisterNetworkCallbacks() {
        if (mNetworkCallback != null) {
            mConnectivityManager.unregisterNetworkCallback(mNetworkCallback);
            mNetworkCallback = null;
        }
        if (mDefaultNetworkCallback != null) {
            mConnectivityManager.unregisterNetworkCallback(mDefaultNetworkCallback);
            mDefaultNetworkCallback = null;
        }
    }

    private void manageNetworkCallbacks() {
        if (mMode == MODE_DISABLED) {
            // Unregister callbacks if disabling
            unregisterNetworkCallbacks();
            return;
        }

        // Register callbacks if enabling
        if (mNetworkCallback == null) {
            mNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onLinkPropertiesChanged(
                        Network network, LinkProperties linkProperties) {
                    Message msg = new Message();
                    msg.what = MESSAGE_TYPE_ADD_NETWORK;
                    msg.obj = new LinkPropertiesHolder(network, linkProperties);
                    mTrafficHandler.sendMessage(msg);
                }

                @Override
                public void onLost(Network network) {
                    Message msg = new Message();
                    msg.what = MESSAGE_TYPE_REMOVE_NETWORK;
                    msg.obj = network;
                    mTrafficHandler.sendMessage(msg);
                }
            };

            NetworkRequest request =
                    new NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            .build();

            mConnectivityManager.registerNetworkCallback(request, mNetworkCallback);
        }

        if (mDefaultNetworkCallback == null) {
            mDefaultNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    updateViewState();
                }

                @Override
                public void onLost(Network network) {
                    updateViewState();
                }
            };

            mConnectivityManager.registerDefaultNetworkCallback(mDefaultNetworkCallback);
        }
    }

    private final CustomStatusBarItem.DarkReceiver mDarkReceiver =
            new CustomStatusBarItem.DarkReceiver() {
                public void onDarkChanged(ArrayList<Rect> areas, float darkIntensity, int tint) {
                    mIconTint = tint;
                    mSpeedNumber.setTextColor(mIconTint);
                    mSpeedUnit.setTextColor(mIconTint);
                }
                public void setFillColors(int darkColor, int lightColor) {}
            };

    private final CustomStatusBarItem.VisibilityReceiver mVisibilityReceiver =
            new CustomStatusBarItem.VisibilityReceiver() {
                public void onVisibilityChanged(boolean isVisible) {
                    if (mNetworkTrafficIsVisible != isVisible) {
                        mNetworkTrafficIsVisible = isVisible;
                        updateViewState();
                    }
                }
            };

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();

        CustomStatusBarItem.Manager manager = CustomStatusBarItem.findManager((View) this);
        manager.addDarkReceiver(mDarkReceiver);
        manager.addVisibilityReceiver(mVisibilityReceiver);

        mObserver.observe();
        updateSettings();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        mObserver.unobserve();
        unregisterNetworkCallbacks();
    }

    class SettingsObserver extends ContentObserver {
        SettingsObserver(Handler handler) {
            super(handler);
        }

        void observe() {
            ContentResolver resolver = mContext.getContentResolver();
            resolver.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.NETWORK_TRAFFIC_MODE), false, this,
                    UserHandle.USER_ALL);
            resolver.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.NETWORK_TRAFFIC_AUTOHIDE), false,
                    this, UserHandle.USER_ALL);
            resolver.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.NETWORK_TRAFFIC_UNITS), false, this,
                    UserHandle.USER_ALL);
        }

        void unobserve() {
            mContext.getContentResolver().unregisterContentObserver(this);
        }

        @Override
        public void onChange(boolean selfChange) {
            updateSettings();
        }
    }

    private boolean isConnectionAvailable() {
        return mConnectivityManager.getActiveNetwork() != null;
    }

    private void updateSettings() {
        ContentResolver resolver = mContext.getContentResolver();

        mMode = Settings.Secure.getInt(resolver, Settings.Secure.NETWORK_TRAFFIC_MODE, 0);
        mAutoHide =
                Settings.Secure.getInt(resolver, Settings.Secure.NETWORK_TRAFFIC_AUTOHIDE, 0) == 1;
        mUnits = Settings.Secure.getInt(
                resolver, Settings.Secure.NETWORK_TRAFFIC_UNITS, UNITS_AUTOBYTES);

        manageNetworkCallbacks();

        switch (mUnits) {
            case UNITS_KILOBITS:
                mAutoHideThreshold = AUTOHIDE_THRESHOLD_KILOBITS;
                break;
            case UNITS_MEGABITS:
                mAutoHideThreshold = AUTOHIDE_THRESHOLD_MEGABITS;
                break;
            case UNITS_KILOBYTES:
            case UNITS_AUTOBYTES:
                mAutoHideThreshold = AUTOHIDE_THRESHOLD_KILOBYTES;
                break;
            case UNITS_MEGABYTES:
                mAutoHideThreshold = AUTOHIDE_THRESHOLD_MEGABYTES;
                break;
            default:
                mAutoHideThreshold = 0;
                break;
        }
        updateViewState();
    }

    private void updateViewState() {
        mTrafficHandler.sendEmptyMessage(MESSAGE_TYPE_UPDATE_VIEW);
    }

    private static class LinkPropertiesHolder {
        private final Network mNetwork;
        private final LinkProperties mLinkProperties;

        public LinkPropertiesHolder(Network network, LinkProperties linkProperties) {
            mNetwork = network;
            mLinkProperties = linkProperties;
        }

        public Network getNetwork() {
            return mNetwork;
        }

        public LinkProperties getLinkProperties() {
            return mLinkProperties;
        }
    }
}
