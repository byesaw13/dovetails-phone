# Dovetails Phone

Android app for the business handset. It is not on the Play Store.

It connects to Dovetails FSM at `https://app.mydovetails.com` with the phone key already on that server. Texts, calls, and truck location post to `/api/internal/phone/*`. Do not generate a new phone key.

The server, the key, and location ingest stay in [ai-fsm](https://github.com/byesaw13/ai-fsm).

## Download

The signed APK is published from this repo when `main` builds:

`https://github.com/byesaw13/dovetails-phone/releases/download/phone-<version>/dovetails-phone-<version>.apk`

Current file: [dovetails-phone-1.3.0.apk](https://github.com/byesaw13/dovetails-phone/releases/download/phone-1.3.0/dovetails-phone-1.3.0.apk) (published when this version merges to `main`).

If Android says the package conflicts with the installed app, uninstall Dovetails Phone first, then install this file. Calls and texts already stored on the server stay.

## Customer-text notifications (1.3.0)

One notification per conversation (per customer number), shown as a chat.

- Channel **Customer texts** (`customer_texts_quiet`, low): every text on the business SIM, at once, silent. Comes from the phone's own SMS data, so spam and personal texts show here too.
- Channel **Customer alerts** (`customer_alerts`, high): only when the FSM says the conversation needs you. The app pulls `GET /api/internal/phone/alerts` each pass (20 s at most) and acks with `POST /api/internal/phone/alerts/ack`. A `clear` takes the notification away.
- Buttons, at most three (Android's limit): Reply (type it), Send suggested reply (when there is one), Mark done (`POST /api/internal/phone/conversations/<id>/done`), Call. Call drops off when all four apply. Tapping opens the conversation in the web app.
- Texting the number yourself (Samsung Messages or Reply) takes the notification away.

The server switch is `CONVERSATION_ALERTS=phone` (or `both`) in ai-fsm. See `docs/working/dovetails-phone-app.md` there.

## Build

```bash
./gradlew test lintDebug assembleDebug
```

A signed release needs `DOVETAILS_PHONE_KEYSTORE` and `DOVETAILS_PHONE_KEYSTORE_PASSWORD` in the environment. The keystore is not in git. Bump `versionCode` in `app/build.gradle.kts` for every release.
