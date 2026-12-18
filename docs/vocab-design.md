# Vocabulary from what you watch: the TV side

DualSub already reads every subtitle line on the TV and translates it. It
also writes those lines down, so the phone app DualSub Vocab (its own repo)
can turn them into German vocabulary practice: meaning, gender, plural, verb
forms and case, with the words met most often learned first.

This document covers DualSub's part: the transcripts and the sync API the
phone uses. The phone app's design (analysis, recap, practice) lives in its
repo, in `docs/design.md`.

## The split

| | TV (DualSub, this app) | Phone (DualSub Vocab) |
|---|---|---|
| Job | Write down what was shown | Everything else: analysis, picking words, practice |
| Why | Its CPU goes to OCR; it must stay out of the video app's way | Has CPU, storage, and you holding it |
| Language analysis | None | Dictionary forms, word types, grammar |

The TV exports raw transcripts, not word lists. Raw lines keep the sentence
each word came in (needed for case practice), and the phone can re-analyse
them whenever its word logic improves.

## 1. TV: one transcript per session

Every translated line is appended to a transcript for the current session:

```
files/transcripts/20261218-201433.jsonl
{"at":1766085273120,"app":"de.swr.avp.ard.tv","src":"DE","de":"Ich habe dem Mann geholfen.","en":"I helped the man."}
{"at":1766085276804,"app":"de.swr.avp.ard.tv","src":"DE","de":"Wo warst du gestern?","en":"Where were you yesterday?"}
```

- `at`: when the line was shown (ms since 1970). `src`: the language that was
  on screen. `de`/`en`: German and English, whichever direction was translated.
  In English -> German mode, `de` is the machine translation.
- `app`: the video app in front, when the TV lets DualSub see it (see below);
  otherwise left out.
- A line is recorded once each time it appears. The same line read again
  across a fade (already filtered for the overlay) is not recorded again.
- Unreadable reads (`~` on screen) are not recorded.

### Sessions: the phone starts and ends them

You know when an episode starts and ends, so the phone app has two buttons:

- **Start session**, with a name ("Tatort S12E3"). Ends whatever was open,
  and opens a named session. The file's first line is a header:
  `{"start":1766085270000,"name":"Tatort S12E3"}`.
- **End session and collect words.** Ends it; the phone fetches it at once
  and opens the recap. No alert is needed: you're already holding the phone.

Backups, so nothing is lost when you forget:

| Forgot to... | What happens |
|---|---|
| press start | Lines go into an automatic session. It ends after 15 minutes without subtitles, or when a line comes from another app. Name it on the phone afterwards |
| press end | A named session ends after 3 hours without subtitles (a dinner break doesn't split it). Switching apps doesn't end it |

Any open session ends when the overlay stops. A session started and ended
with no lines in it is not kept.

The foreground app comes from `UsageStatsManager`, which needs a one-time
grant over adb:

```
adb shell appops set de.dualsub.overlay GET_USAGE_STATS allow
```

Without it, sessions still work; they just carry no `app`, and automatic
sessions don't split on app changes.

### Disk

An episode is around 50-100 KB. The TV keeps at most 20 MB of transcripts
(over 200 episodes) and drops the oldest past that, so a phone that never
syncs can't fill the TV.

## 2. TV -> phone: phone pulls, TV deletes only after confirmation

DualSub serves the transcripts over HTTP on port 8723, on the TV's Tailscale
and LAN addresses, while the overlay is running.

| Request | Answer |
|---|---|
| `POST /v1/start` `{"name":"Tatort S12E3"}` | Start a named session, ending any open one: `{"id","name"}` |
| `POST /v1/end` | End the open session: `{"ended":"<id>","lines":n}`, or `{"ended":null}` |
| `GET /v1/sessions` | `{"sessions":[{"id","open","named","name","lines","bytes","first","last"}]}` |
| `GET /v1/sessions/<id>` | The transcript (`application/x-ndjson`) |
| `DELETE /v1/sessions/<id>` | Phone has stored it: the TV deletes it. `409` while the session is open |

Every request needs `Authorization: Bearer <code>`. The code is created on
first start, kept in `files/sync_code`, and shown on the app's screen on the
TV, along with the session being recorded. You type it into the phone app once. Anyone in the room can read it off
the screen, which is the point: it keeps other devices on the network out,
not people at the TV.

Nothing is deleted until the phone says it has the file, so a sync that
breaks off halfway loses nothing.

## Open questions

- Should the sync endpoint also run while the overlay is off? (It currently
  runs with the overlay, which is on whenever the TV is.)
