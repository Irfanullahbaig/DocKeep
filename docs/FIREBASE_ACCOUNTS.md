# Accounts, cloud backup and usage stats

DocKeep stays offline-first. Signing in is optional, and documents only leave the phone when
the user backs them up to **their own Google Drive**.

| What | Where | Cost |
| --- | --- | --- |
| Who signed up (email, sign-up date, last sign-in) | Firebase console → Authentication → Users | Free |
| Per-user details (app version, document count, last seen, last backup) | Firestore → `users` collection | Free (Spark: 50k reads / 20k writes a day) |
| How many people use the app (daily/monthly active users, countries, installs), signed in or not | Firebase console → Analytics → Dashboard | Free |
| The documents themselves | The user's own Google Drive, hidden app-data folder (`drive.appdata`) | Free for you; uses the user's Drive storage |

Firebase Cloud Storage isn't used: since February 2026 it needs the paid Blaze plan.

## Where to look

- **Number of users and who they are:** [Authentication → Users](https://console.firebase.google.com/project/dockeep-7a83d/authentication/users)
- **Details per user:** [Firestore → users](https://console.firebase.google.com/project/dockeep-7a83d/firestore/databases/-default-/data/~2Fusers)
- **Active users, including people who never sign in:** [Analytics dashboard](https://console.firebase.google.com/project/dockeep-7a83d/analytics). Data shows up within about 24 hours. Use DebugView to see a test phone live.

The security rules in `firestore.rules` let each signed-in user read, write and delete only their
own `users/{uid}` row. The app can't list other users. The console ignores rules, so you see all.

## Console setup (already done on 2026-12-03)

1. Authentication: Email/Password and Google turned on. Public name "DocKeep", support email iubaig123@gmail.com.
2. Firestore: `(default)` database in `asia-south1` (Mumbai), production mode, rules from `firestore.rules`.
3. Google Cloud: Google Drive API enabled; `drive.appdata` added under Google Auth Platform → Data Access.
   It's a non-sensitive scope, so Google doesn't need to verify the app.
4. Google Analytics was already linked.

To change the rules later, edit `firestore.rules` and paste it into Firestore → Rules → Publish
(or run `firebase deploy --only firestore:rules`).

## Still to do by hand

### 1. Add the SHA fingerprints (Google sign-in won't work without them)

Firebase → Project settings → Your apps → each Android app → **Add fingerprint**. Add SHA-1 and SHA-256 for:

- `com.irfan.dockdeep.app.debug` (DocKeep Debug): your Mac's debug key
  `keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android`
- `com.irfan.dockdeep.app` (DocKeep):
  - your upload key (the keystore in `keystore.properties`), for builds you install yourself
  - **the Play App Signing key**, for the version people download from Google Play.
    Play Console → DocKeep → Test and release → App integrity → App signing → "App signing key certificate".

### 2. Download the new google-services.json

After the fingerprints are in, download `google-services.json` again from Project settings and put it
in `app/`. The new file contains the OAuth web client that Google sign-in needs. With the old file,
the app hides the Google button and offers email only.

### 3. Play Console

- **Data safety form**, update it to say the app collects:
  - Personal info → Email address and Name: collected, for Account management; optional.
  - App activity → App interactions, and Device or other IDs: collected, for Analytics; not shared.
  - Files and docs (and Photos): the backup sends them off the phone to the user's own Google Drive.
    To be safe, declare them as collected, optional, for App functionality (backup), not shared.
  - Data is encrypted in transit: Yes. Users can request deletion: Yes (in-app "Delete account").
- **Advertising ID**: answer **No**. The app removes the `AD_ID` permission and turns off ad-ID collection.
- **Account deletion**: Play requires a web link too. Add a line to your privacy policy page, for example:
  "To delete your DocKeep account, open DocKeep → Settings → Delete account, or email
  iubaig123@gmail.com from the address you signed up with." Put that page's URL in
  App content → Data safety → Delete account URL.
- **Privacy policy**: add sections on sign-in (email, name), Firebase Analytics (anonymous usage),
  and Google Drive backup (stored in the user's own Drive; the developer can't see it).

## How the app uses it

- Settings → **Account and backup**: sign in, back up now, restore, daily automatic backup,
  delete the Drive backup, sign out, delete account.
- Backups are the same zip as "Export backup", uploaded to Drive's hidden app folder. One file,
  replaced on each backup. Automatic backup runs at most once a day, on any network, only when
  something changed.
- On each app start, a signed-in user's `users/{uid}` row is updated (last seen, app version,
  document count). Nothing about document contents is sent.
