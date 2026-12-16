# bgminject — Supabase Backend Setup

This repository connects to your existing Supabase project. No admin dashboard or hardcoded sample roster is bundled in the Android app.

## 1. Apply Database Schema & Storage Buckets
Run `supabase/migrations/001_initial_schema.sql` and `supabase/migrations/002_independent_package_visibility.sql` in **Supabase Dashboard → SQL Editor** or via Supabase CLI:

```bash
supabase db push
```

This creates and maintains:
- Tables: `heroes`, `hero_roles`, `skins`, `skin_packages`, `installation_history`, `app_settings`
- Trigger: `trg_increment_skin_install_count` (updates `skins.install_count` from verified installations)
- Buckets: `hero-assets` (public), `skin-artwork` (public), `moba-skins` (private)
- Row-Level Security policies ensuring published packages remain visible & downloadable independently of `skins.is_published`.

## 2. Deploy the Signed Download Edge Function (`get-skin-download-url`)
Link your Supabase project and deploy `supabase/functions/get-skin-download-url`:

```bash
supabase login
supabase link --project-ref <your-project-ref>
supabase functions deploy get-skin-download-url --no-verify-jwt
```

### Required Server-Side Secrets
`SUPABASE_URL` and `SUPABASE_SERVICE_ROLE_KEY` are automatically injected into Supabase Edge Functions by the Supabase platform (`Deno.env.get(...)`). Do **not** set them in `.env` or expose `SUPABASE_SERVICE_ROLE_KEY` in the Android app or admin frontend. If deploying via CLI and overriding manually, use:

```bash
supabase secrets set SUPABASE_URL="https://<your-project-ref>.supabase.co" SUPABASE_SERVICE_ROLE_KEY="<your-service-role-key>"
```

### Verify Deployment & Actual Download
1. Test the function with `curl` using a published, compatible `package_id` and your public `anon` key:
   ```bash
   curl -i -X POST "https://<your-project-ref>.supabase.co/functions/v1/get-skin-download-url" \
     -H "apikey: <your-anon-key>" \
     -H "Authorization: Bearer <your-anon-key>" \
     -H "Content-Type: application/json" \
     -d '{"package_id":"<published-compatible-package-uuid>"}'
   ```
2. Confirm HTTP `200` with `{"signed_url":"...","expires_in":300,...}`, then test downloading the returned `signed_url`:
   ```bash
   curl -I "<signed_url>"
   ```

## 3. Configure Android App Secrets
In **AI Studio -> Secrets** (or local `.env`, never committed), set:
- `SUPABASE_URL=https://<your-project-ref>.supabase.co`
- `SUPABASE_ANON_KEY=<your-public-anon-key>`

Never place the `service_role` key in the Android app.
