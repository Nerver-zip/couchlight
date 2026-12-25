# Google Drive

Drive's entry in Android's file picker downloads each whole movie before the first byte can be read, so
the app refuses it and uses Drive's official API instead. That needs a Google Cloud project that
belongs to the developer. App users never see it.

## Only for yourself

Google's [Personal mode](https://support.google.com/cloud/answer/15544987) has no verification, no
warning screen and no weekly expiry, but only the Google account that creates it can log in. So create it
with the account that holds the movies. It cannot be changed to another type later. Google does not say
whether it accepts the Drive permission this app needs, which is a restricted one. If it is refused, use
the second way.

1. Open the [Personal mode page](https://console.cloud.google.com/auth/overview/personal), create a
   project and choose **Android** as the application type.
2. Enter the package `dev.cloudtv.bridge` and the SHA-1 of the certificate that signs your build:

   ```sh
   scripts/gradle.sh :app:signingReport                  # a build from this computer
   apksigner verify --print-certs couchlight-0.1.0.apk   # a release from GitHub
   ```

3. In the same project, enable the
   [Google Drive API](https://console.cloud.google.com/apis/library/drive.googleapis.com).
4. Keep `googleDrive=true` in `gradle.properties`, install the build signed with that certificate and
   choose **Google Drive**. No client id or secret goes into the code: Google matches the package
   name and the certificate.

## For a few other people too

In another project, configure **Google Auth Platform** as External, leave it in Testing, add each address
under **Audience > Test users**, add the `drive.readonly` scope under **Data Access**, and create the
Android client under **Clients**. Up to 100 listed users can log in. Each sees a warning and has to agree
again every seven days.

## Certificates

Google knows the app by its package name and certificate, so a build signed with another certificate
cannot log in until that one is registered too. That goes for every computer that builds the app, and for
the releases on GitHub, which have a certificate of their own. Create one Android client for each. This has
not been tried in Personal mode.

An installed app does not have to be updated after a registration. A pair of package name and certificate
can belong to only one Google project at a time. Set `googleDrive=false` to leave Google Drive out of a
build that will not be registered.

## The permission

The app asks for `drive.readonly`. The narrower `drive.file` is documented only for files opened or
shared through a picker, not for videos that already are in a chosen folder. `drive.readonly` is a
restricted scope, so distributing the app publicly requires Google's verification.
