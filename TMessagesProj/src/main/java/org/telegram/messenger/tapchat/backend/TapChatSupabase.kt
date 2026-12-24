/*
 * TapChat Supabase backend bootstrap.
 *
 * The Android client must only receive the project's publishable/anon key.
 * Never place a service_role or secret API key in the APK.
 */
package org.telegram.messenger.tapchat.backend

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.storage.Storage
import org.telegram.messenger.BuildConfig
import kotlin.time.Duration.Companion.seconds

/**
 * Owns the single Supabase client used by the TapChat Android data layer.
 *
 * Initialization is explicit so existing Telegram-backed screens are not
 * silently redirected before the Supabase auth and message repositories are
 * wired into the UI.
 */
object TapChatSupabase {
    @Volatile
    private var instance: SupabaseClient? = null

    fun isConfigured(): Boolean =
        BuildConfig.SUPABASE_URL.isNotBlank() &&
            BuildConfig.SUPABASE_PUBLISHABLE_KEY.isNotBlank()

    @Synchronized
    fun initialize(): SupabaseClient {
        check(isConfigured()) {
            "TapChat Supabase is not configured. Set SUPABASE_URL and " +
                "SUPABASE_PUBLISHABLE_KEY in the root local.properties file."
        }

        instance?.let { return it }

        return createSupabaseClient(
            supabaseUrl = BuildConfig.SUPABASE_URL.trim(),
            supabaseKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()
        ) {
            install(Auth) {
                autoLoadFromStorage = true
                alwaysAutoRefresh = true
            }
            install(Postgrest)
            install(Realtime) {
                reconnectDelay = 5.seconds
            }
            install(Storage)
        }.also { instance = it }
    }

    fun getOrNull(): SupabaseClient? =
        if (isConfigured()) initialize() else null
}
