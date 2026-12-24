/*
 * TapChat build-time configuration.
 *
 * This file intentionally contains no third-party or private credentials.
 * Configure your own Telegram API ID/hash before enabling the legacy MTProto
 * transport. Supabase configuration is supplied separately through Gradle
 * BuildConfig fields and local.properties / CI environment.
 *
 * Based on the public Telegram Android BuildVars configuration pattern.
 * Licensed under GNU GPL v2 or later, consistent with the project source.
 */
package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

public final class BuildVars {

    private BuildVars() {
        // Utility class.
    }

    public static final boolean DEBUG_VERSION = BuildConfig.DEBUG_VERSION;
    public static final boolean DEBUG_PRIVATE_VERSION = BuildConfig.DEBUG_PRIVATE_VERSION;
    public static boolean LOGS_ENABLED = DEBUG_VERSION;

    public static final boolean USE_CLOUD_STRINGS = true;
    public static final boolean CHECK_UPDATES = false;
    public static final boolean NO_SCOPED_STORAGE = Build.VERSION.SDK_INT <= 29;

    public static final int BUILD_VERSION = 7421;
    public static final String BUILD_VERSION_STRING = BuildConfig.BUILD_VERSION_STRING;

    /*
     * Deliberately unconfigured. Telegram requires an API ID/hash issued for
     * this application at https://my.telegram.org/apps. Do not use Telegram's
     * official application's credentials in a third-party fork.
     */
    public static final int APP_ID = 0;
    public static final String APP_HASH = "";

    // Optional provider integrations remain disabled until TapChat owns keys.
    public static final String SAFETYNET_KEY = "";
    public static final String BING_SEARCH_KEY = "";
    public static final String FOURSQUARE_API_KEY = "";
    public static final String FOURSQUARE_API_ID = "";
    public static final String FOURSQUARE_API_VERSION = "20150326";
    public static final String SMS_HASH = "";
    public static final String PLAYSTORE_APP_URL =
            "https://play.google.com/store/apps/details?id=com.ava2lon.tapchat";
    public static final String HUAWEI_STORE_URL = "";
    public static final String GOOGLE_AUTH_CLIENT_ID = "";
    public static final String HUAWEI_APP_ID = "0";

    // Billing/passkey integrations are not enabled for this fork by default.
    public static final boolean IS_BILLING_UNAVAILABLE = true;
    public static final boolean SUPPORTS_PASSKEYS = false;
    public static final boolean SUPPORTS_FPNV = false;

    static {
        if (ApplicationLoader.applicationContext != null) {
            SharedPreferences preferences =
                    ApplicationLoader.applicationContext.getSharedPreferences(
                            "systemConfig", Context.MODE_PRIVATE);
            LOGS_ENABLED = DEBUG_VERSION
                    || preferences.getBoolean("logsEnabled", DEBUG_VERSION);
        }
    }

    public static boolean useInvoiceBilling() {
        return IS_BILLING_UNAVAILABLE
                || BillingController.billingClientEmpty
                || ApplicationLoader.isStandaloneBuild()
                || isHuaweiStoreApp();
    }

    private static Boolean betaApp;

    public static boolean isBetaApp() {
        if (betaApp == null) {
            betaApp = ApplicationLoader.applicationContext != null
                    && ApplicationLoader.applicationContext.getPackageName().endsWith(".beta");
        }
        return betaApp;
    }

    public static boolean isHuaweiStoreApp() {
        return ApplicationLoader.isHuaweiStoreBuild();
    }

    public static String getSmsHash() {
        return SMS_HASH;
    }
}
