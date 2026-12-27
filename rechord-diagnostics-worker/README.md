# ReChord Diagnostics Worker

Zero-dependency Cloudflare Worker that relays structured in-app diagnostic reports from ReChord to a private Discord Forum (or text) channel and returns a short Reference ID (`RC-XXXXXX`).

## Endpoints

- `GET /health` → `200 { "ok": true }`
- `POST /api/diagnostics/submit` → accepts `application/json` (`<= 320 KB`) or `multipart/form-data` (`<= 8.5 MB`, up to 3 screenshots or short MP4/WebM videos totaling `<= 7.5 MB` alongside the `<= 260 KB` `.txt` log), validates required `description` and `report`, applies best-effort per-isolate rate limiting (3 reports per 10 minutes per IP), neutralizes mentions, posts a Discord Forum thread with a structured embed + attachments, and returns `200 { "ok": true, "referenceId": "RC-XXXXXX" }`.

## Environment Variables & Secrets

- `DISCORD_DIAGNOSTICS_WEBHOOK_URL` **(Secret, required):** Discord webhook URL for your private diagnostics Forum channel.
- `DISCORD_CHANNEL_TYPE` *(optional, default `"forum"`)*: Set to `"text"` only if posting to a regular text channel instead of a Forum channel.
- `DISCORD_FORUM_TAG_MAP` *(optional)*: JSON map of category keys (`playback_audio`, `usb_dac`, `streaming_sources`, `downloads_local`, `crash_ui`, `other`, `crash`) to Discord Forum tag snowflake IDs.

## Deploy & App Wiring

1. In Cloudflare (**Workers & Pages → Create → Workers → Continue with GitHub**), select this repository with **Path** = `/rechord-diagnostics-worker` and **Deploy command** = `npx wrangler deploy`.
2. Add Secret `DISCORD_DIAGNOSTICS_WEBHOOK_URL` in **Settings → Variables and Secrets** (or `npx wrangler secret put DISCORD_DIAGNOSTICS_WEBHOOK_URL`).
3. Verify `GET https://<worker-name>.<subdomain>.workers.dev/health` returns `{"ok":true}`.
4. Set GitHub Actions Repository Variable `DIAGNOSTICS_API_URL` (and optionally `local.properties`) to `https://<worker-name>.<subdomain>.workers.dev`.

## Local Test

```bash
node --test test/*.test.js
```
