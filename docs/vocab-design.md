# Vocabulary from what you watch: design

DualSub already reads every subtitle line on the TV and translates it. This
design turns those lines into German vocabulary practice on the phone:
meaning, gender, plural, verb forms and case (Akkusativ, Dativ), with the
words you meet most often in your own shows learned first.

Status: step 1 (TV transcripts and sync) is being built. The rest is a plan.

## The split

| | TV (this app) | Phone (new app) |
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

## 3. Phone: analysis

1. **Pull** closed sessions, store them, confirm each one (the TV deletes it).
2. **Split** each German line into words.
3. **Look up** each word in an offline dictionary built from Wiktionary
   (kaikki.org's extracted German data), shipped as SQLite. A single lookup
   gives:
   - the dictionary form ("Männern" -> *Mann*, "ging" -> *gehen*)
   - word type
   - nouns: gender, plural, genitive
   - verbs: Präteritum, Partizip II, Perfekt with *hat* or *ist*, the case(s)
     it takes where Wiktionary has them
   - prepositions: Akkusativ, Dativ, Genitiv or two-way
4. **Drop the noise.** OCR errors aren't in the dictionary, so they fall out
   by themselves. Names and very common function words (articles, pronouns)
   go on an ignore list; articles are practised through case clozes instead.
5. **Count exposure** for each word: total times seen, number of different
   sessions, when last seen, and the 2-3 best example lines (short, and with
   every other word known where possible).

Gaps in Wiktionary (mostly which case a verb takes, and useful phrases) can
later be filled by an LLM call per new word, cached forever. Not needed for a
first version.

## 4. Phone: two ways to learn

### After an episode: the recap (about 5 minutes)

Opens when you press "end session and collect words", while the scenes are
fresh:

1. **Summary first:** "You knew about 91% of the words. 6 words you're
   learning came up."
2. **Words you're learning that appeared:** a quick check of each, shown with
   its line from the episode. Counts as a real review.
3. **New words**, most frequent in the episode first, capped at about 15-20:
   swipe **know it / learn it / ignore**. "Learn it" puts the word in the
   queue.

An episode has 1,000+ different words and most are known, so the recap never
shows them all: only what's new or in progress.

### In your free time: regular learning

1. Due reviews first, scheduled by FSRS (the scheduler Anki uses).
2. Then a few new words from the queue (default 10 a day), picked by exposure
   across *all* sessions, not just the last one.
3. Card types mixed, not in blocks.

### Picking words

Score = how often the word appears in your shows (most weight) + in how many
different sessions (so one episode's plot word doesn't take over) + a general
German frequency list (to break ties). Words marked "know it" or "ignore" are
never offered again.

The first time, a sorting screen goes through the most frequent words quickly
(know it / learn it / ignore), so the queue doesn't start with *gehen* and
*Haus*.

## 5. Cards

Every card asks before it shows (retrieval, not re-reading). A word starts
with recognition (DE -> EN) and moves on to production (EN -> DE, typed, with
the article) once it is solid.

Gender is colour-coded everywhere: **der** blue, **die** red, **das** green.
Nouns are never shown without their article.

| Card | Front | Back |
|---|---|---|
| Meaning | *der Tisch* + its line from your show | the table |
| Article (typed) | the table · [___ Tisch] | **der** Tisch, pl. die Tische |
| Plural | der Tisch -> plural? | die Tische |
| Verb forms | helfen -> Perfekt? | hat geholfen (half) |
| Verb case | helfen + ? | + Dativ: *jemandem helfen* |
| Case cloze | Ich habe [d___] Mann geholfen. | **dem**: Dativ, because helfen + Dat |
| Two-way preposition | Ich gehe in [d__] Küche. / Ich bin in [d__] Küche. | die (Akk, movement) / der (Dat, location) |

Case clozes are built from your own subtitle lines wherever the dictionary
can tell what case the article is in; otherwise from Wiktionary examples.

## 6. Ideas borrowed

| Idea | From | Here |
|---|---|---|
| Recall beats re-reading | Research on the testing effect | Every card asks first |
| Spaced repetition | Anki / FSRS | Schedules regular learning; recaps and words met again on TV count as reviews |
| Most frequent words first | Frequency research (top ~2,000 words cover ~80% of speech) | Priority = frequency in *your* shows |
| One unknown word per sentence | Krashen's i+1, sentence mining | Example lines chosen so every other word is known |
| The article belongs to the noun | Fluent Forever and others | Always *der Tisch*, colour-coded |
| Gender rules as hints | German grammar | After a wrong answer: "-ung, -heit, -keit -> die", "-chen, -lein -> das" |
| Phrases, not lone words | The lexical approach | *jemandem helfen*, *auf jemanden warten*, *Bescheid sagen* stored as one item with their case |
| Recognise, then produce | Common SRS practice | DE -> EN first, EN -> DE once solid |
| Practise weak spots | Tracking mistakes | Repeated Dat/Akk errors after *mit* bring more of those clozes |
| Hear it | Fluent Forever | Android's German text-to-speech reads each line |
| Leeches | Anki | A word failed again and again gets more examples and a hint, not just more repeats |
| Comprehension % | Nation: ~95-98% known words to follow comfortably | Coverage per episode, tracked over time |
| Short daily sessions | Duolingo | A small daily goal and a streak, nothing more |

## 7. Why the phone app does its own reviewing

An earlier idea was to feed AnkiDroid. Two features need control of the
schedule that AnkiDroid's API doesn't give: the recap counting as a review,
and a word met again on TV counting as one. So the phone app schedules
reviews itself with FSRS, a small, published algorithm. Export to Anki can
be added later.

## Build order

1. **TV:** session transcripts and the sync endpoint. Small, and it starts
   collecting data from the next thing you watch. *(in progress)*
2. **Phone, core:** pull and confirm, offline Wiktionary dictionary, exposure
   counts.
3. **Recap after an episode.**
4. **Regular learning:** FSRS, the card types, gender hints, clozes.
5. **Extras:** weak-spot drills, text-to-speech, coverage over time, streaks.

## Open questions

- Phone app: a second module in this repo, or its own repo?
- Should the sync endpoint also run while the overlay is off? (It currently
  runs with the overlay, which is on whenever the TV is.)
