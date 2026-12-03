# Privacy Policy for Wilt

**Last updated: 3 December 2026**

Wilt is a screen-time app for Android. It counts the time you spend on
Instagram, YouTube and any other app you pick, shows that time back to you, and
can block them once you reach a daily limit you set. With Precise mode turned
on it narrows that to Instagram Reels, YouTube Shorts and the other parts you
choose.

This policy describes what Wilt does with your information. The short version:
Wilt does not collect it, does not send it anywhere, and does not have a server
to send it to.

## What Wilt stores

Wilt stores the following on your device only:

- The daily limit you set, and the mode you chose (time or block).
- How long you have spent in the apps (or, in Precise mode, the parts of them)
  you chose to guard, today and on previous days.
- Your streak, coins, and the clothes you have bought for the cat.

This information is kept in your device's private app storage. Nothing else on
your phone can read it.

## What Wilt does not do

- **No accounts.** There is no sign-up, no login, and no profile.
- **No servers.** Wilt contains no code that sends data over the internet. It
  makes no network requests of any kind.
- **No analytics or tracking.** There are no analytics SDKs, crash reporters,
  advertising identifiers, or third-party trackers in the app.
- **No ads.**
- **No selling or sharing.** Since no data is collected or transmitted, there is
  nothing to sell or share with anyone.
- **No cloud backup.** Automatic Android backup is switched off for this app, so
  your usage history is not copied to Google Drive.

## Usage access (the standard way Wilt works)

By default Wilt uses Android's Usage access. It reads the system's record of
which app came to the front, and uses only that: when an app you chose to guard
is in front, Wilt counts the time and shows its timer, or sends you to the home
screen if it is blocked. Usage access tells Wilt which app is open, never what
is in it.

To keep the timer running while you use other apps, Wilt runs a foreground
service, which Android shows as a silent "Wilt is on" notification.

You grant Usage access yourself in Android Settings, and you can take it away at
any time in the same place.

## The accessibility service (Precise mode, optional)

Precise mode is off unless you turn it on. It uses Android's Accessibility
Service API. This is the only way an Android app can tell what is currently on
screen in another app, and Precise mode needs that to know when a Reel or a
Short is playing, so it can guard only those parts of Instagram and YouTube
rather than the whole app.

You have to turn this on yourself in Android Settings, after Wilt explains what
it reads, and you can turn it off at any time in the same place. Some payment
apps, Google Pay among them, refuse payments while it is on; Wilt says so before
you turn it on.

**What it can see.** Screen content is read in two apps only: Instagram
(`com.instagram.android`) and YouTube (`com.google.android.youtube`). Within
those two apps, it looks for the on-screen signs of a Reels or Shorts player.

Outside those two apps the service asks Android for one thing: a notice when a
different app comes to the front, carrying that app's package name or window
title. It uses this only to notice when you leave Instagram or YouTube, to time
and block an app you added yourself in the Apps sheet, and to recognise payment
apps (see below). It does not read, and is not sent, the contents of any other
app's screen.

**What it does with what it sees.** It increments a timer. Screen contents are
examined in the moment and discarded. Wilt does not record, store, log,
screenshot, or transmit anything it sees. It does not read your messages, your
posts, your account details, or your passwords.

**What it can do.** When you reach your limit, the service navigates away from
the feed. This is why it is permitted to perform gestures.

**Payment apps.** In either mode, Wilt recognises UPI and banking apps so it
never draws over them, never counts them and never blocks one, even if you add
it in the Apps sheet. To know which
apps those are, Wilt looks on the phone for apps that accept UPI payment links or
whose name says bank, UPI, pay or wallet, plus a short list built into Wilt. That
check happens on the phone; no list of the apps on your phone is stored outside
it, collected or sent anywhere.

## Other permissions

- **Display over other apps.** Draws the floating timer pill on top of the apps
  you guard. It shows only your own elapsed time.
- **Foreground service and notifications.** Keep the Usage access watcher
  running and show its silent "Wilt is on" notification. Wilt never asks for
  the notification permission; the watcher runs without it.
- **Run at startup.** Starts the watcher again after the phone restarts or Wilt
  updates, so guarding carries on without opening the app.
- **Internet and network state.** These appear in the app's permission list
  because standard Android app frameworks declare them. Wilt itself makes no
  network requests.
- **Vibrate.** Declared by the app framework.

## Children

Wilt is not directed at children and does not knowingly collect any
information from anyone, regardless of age.

## Removing your data

Uninstalling Wilt deletes everything it has stored. Because nothing is held
anywhere else, that is the end of it. You can also clear the app's data from
Android Settings at any time.

## Changes to this policy

If this policy changes, the updated version will be published at this address and
the date at the top will change. If a future version of Wilt ever collects or
transmits data, that change will be described here before it ships.

## Contact

Questions about this policy or about privacy in Wilt:

**rogerantonybuilds@gmail.com**
