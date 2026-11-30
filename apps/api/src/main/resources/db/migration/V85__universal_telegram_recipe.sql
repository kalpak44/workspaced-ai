-- Update the built-in Telegram bridge for all workspace connector profiles.
-- Keep its stable id, ownership, publication state, ratings and usage history.
UPDATE recipe
SET summary = $summary$Talk to this workspace's agent from Telegram using its active AI connector, with supported images and voice, files, quick-reply buttons, a model switcher and task notifications.$summary$,
    tags = '{telegram,bot,voice,remote-control}',
    content = $recipe$# Telegram bot for your workspace

Set up a private Telegram bot that forwards each message to this workspace's agent and sends the
answer back, so the user can work with the workspace from their phone. Do every step in order and
do not skip a check. Write everything in English unless the user writes in another language.

What it can do when you are done:

- Each Telegram chat is one agent session, kept until `/new`.
- It accepts text, files and forwarded messages. Photos reach the model when image input is
  supported. Voice is transcribed only when the active connector has a verified speech API;
  unsupported media gets a clear explanation and a request for text.
- While the agent works, it shows "typing…" and a one-line status ("🔎 searching", "💻 running a
  command"), then replaces the status with the answer.
- When the agent ends a question with `[[buttons: Yes | No]]`, the line becomes tappable buttons.
- It has a menu with `/new`, `/status`, `/model` (the active connector's models, paged) and `/help`.
- It works with OpenRouter, OpenAI API keys, DeepSeek and ChatGPT plan workspaces through the
  same local OpenCode API. It needs no extra model-provider key.
- A `notify "text"` command lets scheduled tasks message the user.
- Only the user's own Telegram account can use it. Everyone else is ignored.

Out of scope: acting as the user's own Telegram account, WhatsApp, Kubernetes and calendars. Do
not add them, even if they would be easy. Do not request extra AI keys, add a separate speech
provider, or assume every profile supports images or voice.

## 1. Create the bot with BotFather

Walk the user through this. Wait for them to confirm each step before you go on:

1. In Telegram, open **@BotFather** (the blue check mark matters; impostors exist) and press
   **Start**.
2. Send `/newbot`.
3. Send a display name, for example `My Workspace`.
4. Send a username that ends in `bot`, for example `my_workspace_bot`. If it is taken, try another.
5. BotFather answers with a token like `123456789:AA…`. Tell the user to **keep it private and
   not paste it here**.
6. Optional: `/setuserpic` for an avatar, and `/setdescription` for what the bot shows before
   Start.

## 2. Add the token as a secret

Ask the user to open this workspace's **Settings → Secrets** and add a secret named
**`TELEGRAM_BOT_TOKEN`** with the token as its value. Then they press **Restart**, since a secret
reaches the environment only after a restart, and come back to this session once the workspace
is running again.

When they are back, check it without printing it:

```sh
test -n "$TELEGRAM_BOT_TOKEN" && echo set || echo missing
curl -fsS "https://api.telegram.org/bot$TELEGRAM_BOT_TOKEN/getMe" | jq -r '.result.username'
```

If the variable is missing, or `getMe` fails, say which, and ask the user to fix the secret and
restart again. Never echo the token. Do not require `OPENROUTER_API_KEY`, `OPENAI_API_KEY` or
`DEEPSEEK_API_KEY` just to start the bot: agent requests go to the local OpenCode server, which
uses the connector already activated in workspace Profile. Optional voice transcription may
use only that active connector's existing API key, as described below. A ChatGPT plan uses its
existing workspace sign-in; the bot must never read or copy its OAuth tokens.

## 3. Find out who may use the bot

Ask the user to open the bot (`https://t.me/<username>` from `getMe`), press **Start**, and send
it any message. Then read their numeric user id **once**, before anything else polls the bot:

```sh
curl -fsS "https://api.telegram.org/bot$TELEGRAM_BOT_TOKEN/getUpdates" \
  | jq '[.result[].message.from | {id, username, first_name}] | unique'
```

Show the names you found, and ask which one is them if there is more than one. Save the id as a
variable, not a secret (it is not private): add `TELEGRAM_ALLOWED_IDS=<id>` and
`NOTIFY_CHAT_ID=<id>` to `~/.config/workspaced/.env`. Several ids are separated by commas. A
variable applies after a restart, so until then the service sources that file itself (see step
6).

## 4. Check what the bot will talk to

The bot talks to the workspace's own OpenCode server over HTTP, the same API the web app uses.
Never use the `opencode` CLI, which starts a second server for every call.

Read the effective default and model catalog from this server. Never hardcode OpenRouter,
OpenAI, DeepSeek, a model id, or provider credentials in the bridge. If the workspace is still
waiting for ChatGPT sign-in or a profile restart, ask the owner to finish that in workspace
Profile before continuing. The bot never changes connectors or signs in to a provider.

- URL: `http://127.0.0.1:4096`. Every route is under `/api`, with basic auth: the user is
  `opencode`, and the password is `$OPENCODE_SERVER_PASSWORD`, or `$OPENCODE_PASSWORD` when that
  one is empty.
- Check: `curl -fsS -u "opencode:${OPENCODE_SERVER_PASSWORD:-$OPENCODE_PASSWORD}" http://127.0.0.1:4096/api/info`
  should report a `2.x` version. If it does not, stop and tell the user.
- Routes that read the project take `location[directory]=<dir>` as a query parameter. Use
  `~/project`.
- Before you rely on a route, look up its body and answer in the OpenAPI document
  (`curl -fsS https://dev.opencode.ai/v2/openapi.json | jq '.paths["/api/session/{sessionID}/prompt"]'`)
  rather than guessing. The bridge needs these:
  - `POST /api/session`, with `location.directory`, to create a session.
  - `GET /api/session/{id}` to check a session.
  - `POST /api/session/{id}/agent` to set its agent.
  - `POST /api/session/{id}/model` with `{model: {providerID, id}}` to set its model.
  - `POST /api/session/{id}/prompt` with `{text}` and optional `files` to send a message.
    Inspect `PromptInput.FileAttachment`: use `{uri, name}` with an absolute `file:` URL for a
    downloaded file, not a Telegram download URL. A path mentioned in text alone is not an image
    attachment.
  - `GET /api/session/{id}/message?limit=N`, which returns the newest messages first.
  - `POST /api/session/{id}/interrupt` to stop a run.
  - `DELETE /api/session/{id}` to delete a session.
  - `GET /api/event?types=…` for the event stream.
  - `GET /api/model` for the active profile's available model list.
  - `GET /api/model/default` for the active profile's default model.
  - `POST /api/location/reload` to reload instructions and agents.

## 5. Write the bot

Python 3, **standard library only** (`urllib`, `json`, `threading`), so nothing can break on an
upgrade. Put it in `~/telegram-bot/` (the home survives restarts):

- `bridge.py`: the bot.
- `~/.local/bin/notify`: the notification command, executable.
- `~/.config/opencode/agents/telegram.md`: the agent the bot's sessions use.

Keep its state (the update offset, a session per chat, the optional model override per chat,
the last active profile and default model, and the pending buttons) in
`~/.local/state/telegram-bot/state.json`. Write it atomically: a temp file, then rename.

### Discover media support

Refresh the selected model's `capabilities.input` from `GET /api/model` before handling media.
The selected model and the active authentication profile both matter; a provider name alone
never proves that a feature is available.

- **Images:** enable image forwarding only when the selected model explicitly accepts `image`
  and the running OpenCode version supports that file format. Use the prompt's `files` field
  for PNG, JPEG, GIF and WebP; inspect the server schema and attachment documentation first.
  PDF similarly requires `pdf` input. Unknown capabilities mean unavailable, not supported.
- **Voice:** OpenCode V2's current prompt attachment pipeline does not pass audio/video bytes
  to a model, even if a catalog entry advertises audio input. Do not send an audio attachment
  and pretend it was heard. Enable transcription only after verifying a speech-capable model,
  endpoint, authentication method, request format and response format for the active connector
  against its official API documentation and account-visible model metadata. For example,
  OpenAI's transcription API and OpenRouter's audio-input chat API use different request bodies.
  Do not invent a transcription endpoint from an OpenAI-compatible chat base URL.
- For optional transcription, resolve credentials strictly from `WORKSPACED_AI_PROVIDER`:
  `openrouter` → `OPENROUTER_API_KEY`, `openai` → `OPENAI_API_KEY`, `deepseek` →
  `DEEPSEEK_API_KEY`. Use only that provider's managed base URL and verified speech route.
  Never search for another provider's key or fall back to it. An API key for chat does not
  establish speech-model access. Use a non-secret `BOT_ASR_MODEL` only if a verified
  transcription model must be selected explicitly; validate it again after a profile change.
- `openai-chatgpt` has workspace OAuth, not an OpenAI API key. Leave voice unavailable unless
  the local harness explicitly exposes a documented transcription route for that connection.
  Never extract OAuth tokens or send them to a speech endpoint. Text and supported images
  continue working without voice.
- A text-only selected chat model can receive a transcript produced by its active connector's
  verified speech model. If no such route is available, ask for text and keep the bot running.
  Tell the user during setup whether images and voice are available for their profile and why.
  Never label a media feature working until its real request succeeds.
- Recheck media support after profile/model changes. A speech authorization error disables
  voice with an actionable message; it never changes the workspace connector or chooses a
  different billing provider. Keep credentials in the environment only, never state or logs.

### Telegram side

- Long-poll `getUpdates` with `timeout=50` and `allowed_updates=["message","edited_message","callback_query"]`.
  Save the offset after each update, so a restart never replays one.
- Retry `429` and `5xx` responses and network errors with growing pauses. Any other error is
  final, and you log its first 300 characters.
- Drop every update whose `from.id` is not in `TELEGRAM_ALLOWED_IDS`. Answer a stranger's button
  press with an empty `answerCallbackQuery`, and never reply to them.
- On start, call `setMyCommands` with `new`, `status`, `model` and `help`, and log the
  bot's username.
- Split answers into chunks of 4000 characters, and put buttons only on the last chunk.

### A message comes in

1. **Voice and audio** (`voice`, `audio`): if transcription is unavailable, answer "Voice
   transcription is not available with this workspace's active profile. Please send text."
   Otherwise download with `getFile`, enforce a 20 MB limit, and transcribe through the
   verified speech route using the active connector only. Request the original spoken language,
   with punctuation and no translation or summary. Display the transcript as escaped HTML in
   italics, then pass that text to the local agent. An empty transcript gets "I couldn't hear
   any speech" and no agent prompt. On failure, explain it without exposing credentials.
   Do not silently change a model or provider to retry. For `video_note`, transcribe only if
   the verified route accepts it or a local converter already exists and produces an accepted
   audio format; otherwise ask for text or a supported audio file. Do not require conversion
   tools for ordinary bot setup.
2. **Photos and files** up to 20 MB: save them to `~/telegram-bot/inbox/<date>-<name>`. Use the
   largest photo size and sanitize filenames so they stay in the inbox. For supported images
   or PDFs, send the caption plus a real `files` attachment in the OpenCode prompt. When image
   or PDF input is unsupported, say that the file was saved but its visual contents cannot be
   inspected with the current model; ask for a text description or let the user choose a
   supported model with `/model`. Never claim to have seen a file just because it was saved.
   Other documents can be handed to the agent by local path for supported text/file tools;
   audio uploaded as a document follows the same voice capability checks as step 1.
3. **Forwarded messages**: prefix the text with `[forwarded from <name>]`, taken from
   `forward_origin`.
4. **Commands and buttons** (below) are handled by the bridge itself and never reach the agent.
5. Anything else goes to the agent:
   - Send `sendChatAction typing` every 4 seconds until the answer is in.
   - Post a status message, "⏳ thinking…".
   - Refresh the effective model catalog and default before each prompt. Keep model references
     as `{providerID, id}` pairs, not ids alone. Read the active profile from
     `WORKSPACED_AI_PROVIDER` as well: `openai` and `openai-chatgpt` use different authentication
     even though both report provider `openai` in model references.
   - If the profile, default, or available catalog changes, clear stale model overrides and
     pending model buttons. Apply the current default to existing sessions before sending.
     Never fall back to another provider, an old API key, or a static model list. If discovery
     fails or no default model is available, explain that the workspace connection is not ready
     and let the user retry; do not dispatch using a cached model.
   - Make sure the chat's session exists, with agent `telegram` and either a validated override
     or the current default, and create it if it does not. Apply that model before each prompt.
   - Note the newest message id, then `POST …/prompt`.
   - Wait for the answer. Listen to `/api/event` for the session's events, and on each event, or
     every 1.5 seconds, read `…/message?limit=50`. The run has ended once the newest entry is
     `idle` and there is a `user` message newer than the id you noted. The answer is the text of
     the newest `assistant` message after it.
   - While waiting, edit the status line from tool events: `bash` becomes "💻 running a command",
     `webfetch` or `websearch` "🔎 searching the web", file edits "✏️ editing files". Edit it at
     most once every 3 seconds.
   - After 15 minutes, `interrupt` the run and say so.
6. **Deliver** the answer by editing the status message, and send extra messages for further
   chunks. If the agent failed, add a ⚠️ line with the reason instead of staying silent.

### Quick-reply buttons

If the answer contains a line `[[buttons: A | B | C]]`:

- Remove the line, and make up to 4 inline buttons of at most 40 characters each, two per row.
- Each button's `callback_data` is `opt:<chat>:<message>:<index>`. Keep the label in state, and
  only the newest 200 of them.
- Add buttons only when the remaining text contains a `?`.
- A press answers the callback with "→ label", removes the keyboard, and sends the label to the
  agent as the user's next message. A label that is no longer in state gets "This button has
  expired".

### Commands

- `/new`: delete the chat's session in OpenCode, forget it, and answer "Fresh start".
- `/status`: show the session id, the active profile, the effective model (and whether it is
  the default), the working folder, image/voice availability and the bot's uptime.
- `/model`: refresh `GET /api/model` and `GET /api/model/default` and show only the active
  profile's available models. Group by provider/vendor when useful, 8 per page with ◀️ 1/3 ▶️.
  Use the catalog's display names, not provider-specific substring presets. Show prices only
  when the catalog supplies them; unknown pricing is "unavailable", never zero or free.
  Mark the current model with ✅, and show "↩️ Default" when an override is set. Edit the same
  message as the user moves around, never post a new one. Store the full model reference per
  chat and validate it against a fresh catalog before applying it. Default resolves to the
  server's current default, never a hardcoded model. If there is only one model, offer that
  model and Default without inventing extra choices. Reject stale model callbacks after a
  profile/catalog change and ask the user to open `/model` again.
- `/help` and `/start`: one short paragraph on accepted inputs, current image/voice availability,
  plus the command list. Describe unavailable media honestly.
- Keep `callback_data` under 64 bytes. Use indexes, never model ids.

### Instructions that change

OpenCode reads instructions and agents when the location loads. Before each prompt, compare the
modification times of `~/.config/workspaced/instructions/*.md`, `~/.config/opencode/agents/*.md`
and `~/.config/opencode/opencode.json*` with the previous check, and `POST /api/location/reload`
when they changed. That way an instruction the user edits applies from their next Telegram
message.

### `notify`

`notify "text"` sends a message to `$NOTIFY_CHAT_ID` through the same bot. `notify -` sends what
it reads on standard input, and `notify --check` prints the bot's username. It exits non-zero
with a short reason on failure, and chunks at 4000 characters. Scheduled tasks use it, since
nobody is watching them.

### The `telegram` agent

Write `~/.config/opencode/agents/telegram.md` with front matter
`description: Assistant for chatting through Telegram` and `mode: primary`, and allow
`webfetch` and `websearch`. The body tells the agent:

- **Its role:** it is chatting with the user on their phone, and does what they ask in this
  workspace. It answers in the language of their latest message, including a verified voice
  transcript. It never claims to hear audio or see an image that was not actually supplied.
- **Facts:** facts about files, the workspace or the system come from a command it ran in this
  turn. It never invents output, and when something fails it says so plainly.
- **Format:** plain text only, with no Markdown headings, bold, tables or code blocks, since
  Telegram shows them as raw symbols. Short "-" lists are fine. It is short by default, and never
  mentions commands, paths or tools unless asked how something works.
- **Buttons:** when a message ends with a real question whose answer is one of 2–4 short, obvious
  options, it adds the last line `[[buttons: A | B]]`. Never for open questions, free text
  (dates, names, numbers) or small talk.
- **Recurring requests:** "remind me", "every morning", "tell me when…" become a `task`. The
  task's prompt must stand alone, since it runs in a fresh session with no memory of the chat. It
  says what to check and how to report, ending with `notify "…"`, and gives the language to
  report in.
- **Destructive actions:** it asks before deleting, overwriting or anything that costs money.

## 6. Run it as a service

Write `~/.config/workspaced/services/telegram-bot.sh`. This starts the bot within a few seconds,
keeps it running, and starts it again with every workspace start:

```sh
set -a; [ -f "$HOME/.config/workspaced/.env" ] && . "$HOME/.config/workspaced/.env"; set +a
export PATH="$HOME/.local/bin:$HOME/.local/alpine/usr/bin:$PATH"
cd "$HOME/project"
exec python3 "$HOME/telegram-bot/bridge.py"
```

Read `~/.local/state/workspaced/services/telegram-bot.log` until it shows the bot's username
with no traceback. Never run a second copy by hand while the service runs: two pollers on one
token make Telegram answer `409 Conflict`.

## 7. Verify it end to end

Ask the user to do each of these, and check the log after each one:

1. Send "hi". An answer arrives, and "typing…" shows while the agent works.
2. Send a short voice message. If speech is available, the real transcript appears followed by
   an answer. Otherwise the bot asks for text and makes no unsupported model request.
3. Send a photo with a caption. If image input is available, ask a question about its contents
   and check the answer against the image. Otherwise confirm the file is saved and the bot
   explains the limitation without inventing visual details.
4. `/model`: select an available model, then `/status` shows it. Return to Default. If only one
   model is available, check that it is shown correctly and no extra choices are invented.
5. Ask something with two choices ("Should I create a notes folder?"). Buttons appear, and
   pressing one continues.
6. `/new`, then ask "what did I say before?". The bot has no memory of it.
7. Run `notify "Test from the workspace"` yourself. It arrives.

Also verify profile changes with mocked catalog/default responses or an owner-approved real
switch: restart with another connector, keep the bot's saved state, and confirm that `/model`
and the next prompt use the new profile/default with stale overrides and buttons cleared.
Include an `openai` ↔ `openai-chatgpt` case even when the provider id is unchanged. Test an
unavailable catalog as well: the bot must ask the user to retry instead of using cached routing.
Use mocked capability/HTTP responses to cover image/audio supported, unsupported and unknown,
a rejected speech key, and stale media settings after a switch. A successful mock proves branch
handling, not a real provider's media support.
Do not change a real workspace's connector just to run this check without the owner's agreement.

Fix anything that fails before you go on.

## 8. Leave instructions behind

Add `~/.config/workspaced/instructions/telegram-bot.md`, a few lines covering:

- The bot's username and where its code, state, inbox and log are.
- That `TELEGRAM_BOT_TOKEN` is a secret and `TELEGRAM_ALLOWED_IDS` and `NOTIFY_CHAT_ID` are
  variables.
- That tasks report with `notify "…"`.
- That AI requests use the workspace's active OpenCode profile and its discovered models.
- Which media features were verified, their active-profile requirements and fallback behavior.
- That optional speech uses only the active connector and no extra model-provider keys are needed.
- How to restart the bot: `touch` the service file.
- How to turn it off: delete the service file.
- What to check when it stops answering: the log, then `getMe`, then a `409` from a second
  poller.

Then tell the user, in two or three sentences, that the bot is live and how to reach it, and
that it works only while the workspace is running. Suggest a first try: "remind me in 10 minutes
to stretch".$recipe$
WHERE id = '00000000-0000-4000-8000-00000000b009';
