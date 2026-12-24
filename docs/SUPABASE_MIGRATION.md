# TapChat Android — Supabase migration

## Current implementation state

The Android repository is a Telegram Android source fork. Its current login, account state, chats, messages, media transfer, updates, and notifications are coupled to Telegram MTProto and Telegram TL models. The existing screens can be retained, but their data/controller layer must be replaced incrementally; changing only the network client would not complete the migration.

The companion `ava2lon/tapchat-web` repository is currently a development-stage marketing site. It describes a local-first Android app and Supabase realtime sync, but does not contain an Android client implementation to port.

## Supabase project contract

Project: `agwilnbnaswwxnrtjjxv`

Project URL: `https://agwilnbnaswwxnrtjjxv.supabase.co`

Existing public tables inspected:

- `profiles`: `id`, `username`, `display_name`, `avatar_path`, timestamps.
- `conversations`: `id`, `kind` (`direct` or `group`), `title`, `created_by`, timestamps.
- `conversation_members`: `conversation_id`, `user_id`, `role`, `joined_at`, `last_read_at`.
- `messages`: `id`, `conversation_id`, `sender_id`, `client_message_id`, `body`, `message_type`, `reply_to_id`, `metadata`, timestamps and soft-delete fields.
- `device_push_tokens`: Android device registration and FCM token.
- `statuses`, `status_views`, `status_reactions`, `status_replies`, `status_audience_users`, `status_mutes`.

The `supabase_realtime` publication already includes `messages`, `conversation_members`, and `statuses`. The existing storage buckets are private: `chat-attachments` and `status-media`.

RLS is enabled and policies are scoped to authenticated users. Message reads are restricted to conversation members; message inserts require the sender to match `auth.uid()` and the user to be a member. Do not bypass these rules from the Android client.

## Local Android configuration

Add these values to the root `local.properties` file (it must remain untracked):

```properties
SUPABASE_URL=https://agwilnbnaswwxnrtjjxv.supabase.co
SUPABASE_PUBLISHABLE_KEY=sb_publishable_REPLACE_WITH_PROJECT_KEY
```

Use the project's publishable key (or legacy anon key). Never use a Supabase secret or `service_role` key in Android, BuildConfig, resources, or source control. The URL is public configuration; the key is required for the app to authenticate requests and must be protected by RLS.

## Migration stages

1. **Backend bootstrap (completed in this branch):** pin the Supabase Kotlin SDK (3.2.6, selected to stay close to the repository's existing Kotlin 2.2.x toolchain), load local-only project configuration, and provide a shared Auth/PostgREST/Realtime/Storage client. Existing screens remain unchanged in this slice.
2. **Conversation/message repository (initial slice completed):** Added authenticated conversation-list loading with joined conversation metadata, a typed message model, paginated history reads, retry-aware sends using the existing unique sender/client-message key, read-cursor updates, and a filtered Realtime INSERT subscription. Conversation listing and read-cursor updates now derive the user UUID from the persisted Supabase Auth session rather than accepting a caller-supplied user ID, reducing the chance of accidentally querying or updating as another identity. The repository respects the current RLS rules; conversation creation/member invitation is intentionally not attempted because the current client policies do not grant those INSERT operations.
3. **Durable offline outbox (storage and dispatch slices implemented):** Added a separate app-private SQLite outbox with account-scoped idempotency, atomic batch claims, delivery states, retry scheduling fields, stale-send recovery, and acknowledgement cleanup. An explicit dispatcher drains batches into Supabase using the same client UUID and capped exponential backoff. A WorkManager CoroutineWorker and network-constrained scheduler are now available. The primary application initialization path registers periodic recovery when Supabase configuration is present, first use of the outbox also ensures periodic recovery is registered, and each enqueue requests an immediate network-constrained drain. The worker initializes the Supabase client with persisted-session auto-load/refresh and derives its sender from the restored session. A sign-in-specific scheduling hook and message-UI integration are still pending; the outbox is not yet used by the existing Telegram-backed composer. The outbox is local persistence, not end-to-end encryption. A `TapChatMessageComposer` boundary now accepts only typed Supabase conversation/reply UUIDs, derives the sender from the active Supabase session, and durably queues text with a stable caller-reusable `client_message_id`. Its receipt explicitly means locally queued, not remotely delivered. It is intentionally not wired to the Telegram composer yet: the current UI only has Telegram dialog/message identifiers, and no approved identity mapping or Supabase conversation picker exists.
4. **Identity migration:** implement email/OTP or password auth, account/session restoration, sign-out, profile creation, and deep-link verification. Replace Telegram login as the app entry point only after the Supabase flow is tested.
5. **Conversation repository expansion:** map conversation/member/message rows to app-domain models; support direct/group conversations, pagination, idempotent sends using `client_message_id`, reply/edit/delete, and read cursors.
6. **Outbox synchronization integration:** call the scheduler after Supabase session restoration/sign-in and after enqueueing messages; add lifecycle-safe UI state, retries, and reconciliation by `client_message_id`; handle auth/network transitions without duplicate sends.
7. **Realtime:** subscribe to messages filtered by conversation, conversation membership changes, and status events. Add presence/typing using Realtime Presence/Broadcast; these transient events must not be written as fake message rows. Reconnect must trigger history backfill to cover missed events.
8. **Media and push:** upload to the existing private buckets using user-scoped paths and signed URLs; register FCM tokens in `device_push_tokens`; use a trusted server/Edge Function for push fan-out.
9. **UI/controller cutover:** preserve the existing visual components where practical, replace Telegram controllers/TL models with TapChat repositories, and remove MTProto login/messaging dependencies only when all supported flows have replacements.

## Important non-goals / safety constraints

- Supabase Realtime is transport/synchronization, not end-to-end encryption. Do not label chats E2EE without a separately reviewed cryptographic design.
- Telegram voice/video calls, secret chats, bots, channels, payments, and other MTProto features do not become Supabase features automatically. They must be explicitly replaced, redesigned, or removed from the TapChat product scope.
- Do not change the live Supabase schema or RLS policies as part of client-only work. Any required schema changes must be added as reviewed migrations and applied only after approval.
- Keep `main` unchanged until a working Android build and end-to-end auth/chat tests pass.
