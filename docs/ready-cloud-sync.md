# ReadY Cloud Sync setup

ReadY Cloud Sync stores app preferences under the numeric AniList account ID. The Edge Function verifies the AniList access token with AniList on every request, then reads or writes only that account's backup. The AniList token is never written to the database.

Use a dedicated Supabase project for ReadY. Do not reuse a project that contains unrelated app data.

## 1. Create the database table

Open the ReadY Supabase project → SQL Editor → New query. Run the SQL in:

`supabase/migrations/20261218010000_create_ready_user_cloud_backups.sql`

The table has Row Level Security enabled and denies direct access to anonymous/authenticated clients. Only the Edge Function's service role can access it.

## 2. Deploy the Edge Function

Deploy the function at:

`supabase/functions/ready-cloud-sync/index.ts`

The function is configured with JWT verification disabled because ReadY sends an AniList OAuth token, not a Supabase Auth JWT. The function itself verifies that token against AniList and derives the account ID before touching the database.

The Supabase Edge Function runtime provides `SUPABASE_URL` and `SUPABASE_SERVICE_ROLE_KEY`. Keep the service role key on Supabase only. Never add it to the Android app or GitHub.

## 3. Configure the Android build

In GitHub, open the repository Settings → Secrets and variables → Actions → Variables. Add:

- `READY_CLOUD_URL`: the Supabase project URL.
- `READY_CLOUD_ANON_KEY`: the project's publishable/anon API key (not the service role key).

These values are embedded in the APK. The publishable/anon key is designed to be public; security comes from the Edge Function validating the AniList account and the database denying direct access.

Rebuild ReadY from the `ready-rebrand` branch. Cloud Sync remains disabled in APKs built without these two variables.

## What is synchronized

- Theme, appearance, language, reader settings, cache/data saver preferences.
- Saved browse filters, including excluded tags (NO-TAG).
- Browse/source language preferences and extension repository choices.
- Local reading activity summary and ReadY's source-specific reading positions (chapter, page, scroll offset and completion state).

AniList remains the source of truth for manga lists, statuses, scores and AniList-tracked chapter counts. ReadY cloud sync separately stores source-specific page positions so those can follow you between devices. Extension APKs, downloaded chapter files, extension cookies/passwords, custom profile image files and device-specific backup-folder permissions are deliberately not uploaded. Cloud snapshots are capped at 2 MB.
