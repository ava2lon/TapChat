package org.telegram.messenger.tapchat.backend

import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.user.UserInfo

/**
 * Supabase Auth boundary for the TapChat account flow.
 *
 * UI/ViewModels should call this repository rather than Telegram's phone-number
 * authorization controllers. The UI cutover is intentionally a later migration
 * step so the current app is not left with a half-replaced login flow.
 */
class TapChatAuthRepository(
    private val supabase: io.github.jan.supabase.SupabaseClient
) {
    suspend fun signUpWithEmail(email: String, password: String) {
        require(email.isNotBlank()) { "Email is required." }
        require(password.length >= 8) { "Password must contain at least 8 characters." }

        supabase.auth.signUpWith(Email) {
            this.email = email.trim()
            this.password = password
        }
    }

    suspend fun signInWithEmail(email: String, password: String) {
        require(email.isNotBlank()) { "Email is required." }
        require(password.isNotEmpty()) { "Password is required." }

        supabase.auth.signInWith(Email) {
            this.email = email.trim()
            this.password = password
        }
    }

    suspend fun signOut() {
        supabase.auth.signOut()
    }

    fun currentUser(): UserInfo? = supabase.auth.currentUserOrNull()

    fun currentUserId(): String? = currentUser()?.id
}
