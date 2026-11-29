# Slack connector (`slack`)

Messages (with thread replies) from channels the TeamBrain bot is a member of, plus workspace users
and channel membership.

## Requirements

A Slack workspace where you can install apps.

## Slack app setup

1. <https://api.slack.com/apps> → *Create New App* → from scratch.
2. *OAuth & Permissions* → *Bot Token Scopes*:
   - always: `channels:read`, `channels:history`, `users:read`, `users:read.email`
   - only if you'll enable private channels: `groups:read`, `groups:history`
   Redirect URL: `http://localhost:8080/api/v1/oauth/callback`.
3. *Basic Information* → note the **Client ID**, **Client Secret** and **Signing Secret**.
4. Optional, for fast deletions: *Event Subscriptions* → Request URL
   `https://<public-host>/api/v1/webhooks/<connector id>`, bot events `message.channels`
   (`message.groups` for private), `member_joined_channel`, `member_left_channel`, `channel_deleted`,
   `user_change`.
5. **Invite the bot** (`/invite @YourApp`) to each channel to index. The connector never joins
   channels by itself.

## Register and install

```json
{
  "tenant": "kayzen", "type": "slack", "name": "Slack",
  "config": { "clientId": "1234.5678", "includePrivateChannels": false },
  "secrets": { "clientSecret": "<client secret>", "signingSecret": "<signing secret>" }
}
```

`POST …/authorize`, open the URL, install to the workspace; the bot token is stored encrypted and
the workspace id saved as `config.teamId`. Bot tokens don't expire unless token rotation is enabled
on the app; if Slack returns a refresh token it's used.

Local alternative: `"config": {"authMode": "token"}`, secret `botToken` (`xoxb-…`).

| Config | Default | |
|--------|---------|-|
| `includePrivateChannels` | false | private channels the bot was invited to; needs the `groups:*` scopes |
| `channels` | all joined | channel id allow-list |
| `historyDays` | 90 | backfill on first sync |
| `recentHours` | 24 | each run re-reads this much recent history to catch edits and new replies |
| `reconcileDays` | 30 | window re-read (and swept) by reconcile |

## What is synced

| Slack | TeamBrain |
|-------|-----------|
| top-level message + its thread replies | one document, `external_id = <channel>/<ts>` |
| latest of message/reply/edit timestamps (µs) | `source_version` |
| `#channel: first line`, permalink | title, url |
| channel, channelName, private, author, replyCount | metadata |
| users (id, verified email, deleted, bot, guest) | `source_identity` (deactivated → inactive) |
| channel members (+ `workspace` if public) | group `s:…:slack:<channel id>` |
| non-guest, non-bot, active users | group `s:…:slack:workspace` |

## Permissions

- Every message's ACL is just `s:<tenant>:slack:<channel>`.
- **Public channel**: the channel's group contains its members *and* the `workspace` group (active,
  non-guest humans). Guests only through channels they're in.
- **Private channel**: the group contains only the channel's members. Never workspace-wide.
- Making a public channel private (or the reverse) is therefore a membership change, applied on the
  next sync to every message of the channel, however old.
- Private channels are read only with `includePrivateChannels: true` *and* the bot invited.
- Membership is resolved when someone searches, so a person leaving a channel loses access at the
  next sync without any document changing.
- A channel the bot is removed from (or private channels switched off): its documents are deleted
  on the next sync.

## Incremental sync, webhooks, reconcile

- Every run: webhook hints (re-read the thread; gone → deleted), then users, channels and members,
  then each channel's history newer than the last seen message minus `recentHours`.
- **Events API** requests are verified with the signing secret (`X-Slack-Signature`, v0 HMAC) and
  rejected if the timestamp is more than 5 minutes off (replay). Retries are deduplicated by
  `event_id`. `url_verification` is answered.
- **Reconcile** (every 6 h): re-reads the last `reconcileDays`; messages deleted in that window
  are swept.

Deletion latency: seconds with Events API; otherwise within `recentHours` messages are caught by the
next run only if edited/replied (Slack history doesn't report deletions), and deletions are applied
by reconcile (≤ 6 h) for the last 30 days. **The 5-minute target needs the Events API.**

## Limitations

- Files, reactions, DMs and group DMs aren't synced.
- Messages older than `reconcileDays` that are deleted without an event stay until a wider reconcile.
- Users without a visible email (bots, some guests) can't be auto-mapped.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| no documents | invite the bot to channels |
| `missing_scope` error | reinstall the app with the scopes above |
| `reauthorization_required` | token revoked or app uninstalled; authorize again |
| webhook 401 | wrong signing secret, or the server clock is off by > 5 minutes |
