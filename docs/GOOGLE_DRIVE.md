# Use Google Drive

The app can play movies from your Google Drive without downloading them first. Google allows that only to
apps it knows, and has to review an app before strangers may use it. So the download on GitHub has no Google
Drive. Instead, you build your own copy and register it for yourself. It is free, you do it once, and
nobody else gets access to anything.

## Set it up

**You need** a computer with [JDK 21](https://adoptium.net/temurin/releases/?version=21) and
[Android Studio](https://developer.android.com/studio), and a USB cable for the phone.

**1. Get the code.** Then open the folder once in Android Studio, which downloads the missing parts of the
Android SDK.

```sh
git clone https://github.com/Nerver-zip/couchlight.git
cd couchlight
```

**2. Print the two values Google asks for.** On Windows, write `gradlew` instead of `./gradlew`.

```sh
./gradlew -q driveSetup
```

**3. Register your copy.** Open Google's
[Personal mode page](https://console.cloud.google.com/auth/overview/personal) with the Google account that
holds your movies. Create a project, choose **Android** as the application type, and paste the package name
and the SHA-1 certificate from step 2.

**4. Allow it to use Drive.** Open the
[Google Drive API page](https://console.cloud.google.com/apis/library/drive.googleapis.com), check that your
new project is selected at the top, and press **Enable**.

**5. Install the app.** Turn on [USB debugging](https://developer.android.com/studio/debug/dev-options) on the
phone, connect it and run:

```sh
./gradlew installDebug -Psmooth
```

Open Couchlight, choose **Google Drive**, agree on Google's screen and pick your folder. There is no client id
or password to copy into the code: Google recognises the app by the two values.

## If it does not work

| What happens | Why |
| --- | --- |
| "Google Drive did not accept this app" | The values from step 2 and step 3 differ, step 4 was done in another project, or the phone was offline. Google may need a few minutes after a change. |
| Another account cannot log in | In Personal mode, only the account that created the project can. See [For other people too](#for-other-people-too). |
| `SDK location not found` | Open the folder in Android Studio once, or set `ANDROID_HOME`. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | The download from GitHub is installed. It has a different signature, so uninstall it first. |

## Good to know

- **Keep a copy of the key** that step 2 names. A build from another computer, or with a new key, has to be
  registered again.
- Personal mode has no review, no warning screen and no weekly login. It cannot be changed to another type
  later.
- A pair of package name and certificate can belong to only one Google project at a time.
- `googleDrive=false` in `gradle.properties` builds the app without Google Drive.

## For other people too

Create another project, configure **Google Auth Platform** as External and leave it in Testing. Add each address
under **Audience > Test users**, add the `drive.readonly` scope under **Data Access**, and create the
Android client under **Clients**. Up to 100 listed people can log in to the APK you give them. According to
Google, each sees a warning and has to agree again every seven days. This way has not been tried with
Couchlight.

Offering Google Drive to everyone requires Google's verification, because the app asks for `drive.readonly`,
a restricted scope. The narrower `drive.file` is documented only for files opened or shared through a picker, not
for videos that already are in a chosen folder.

## Why not Android's file picker

Drive's entry in the picker downloads each whole movie before the first byte can be read, so the app refuses it
and uses Drive's official API instead.
