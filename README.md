# Dovetails Phone

Android app for the business handset. It is not on the Play Store.

It connects to Dovetails FSM at `https://app.mydovetails.com` with the phone key already on that server. Texts, calls, and truck location post to `/api/internal/phone/*`. Do not generate a new phone key.

The server, the key, and location ingest stay in [ai-fsm](https://github.com/byesaw13/ai-fsm).

## Download

The signed APK is published from this repo when `main` builds:

`https://github.com/byesaw13/dovetails-phone/releases/download/phone-<version>/dovetails-phone-<version>.apk`

Current file: [dovetails-phone-1.2.0.apk](https://github.com/byesaw13/dovetails-phone/releases/download/phone-1.2.0/dovetails-phone-1.2.0.apk).

If Android says the package conflicts with the installed app, uninstall Dovetails Phone first, then install this file. Calls and texts already stored on the server stay.

## Build

```bash
./gradlew test lintDebug assembleDebug
```

A signed release needs `DOVETAILS_PHONE_KEYSTORE` and `DOVETAILS_PHONE_KEYSTORE_PASSWORD` in the environment. The keystore is not in git. Bump `versionCode` in `app/build.gradle.kts` for every release.
