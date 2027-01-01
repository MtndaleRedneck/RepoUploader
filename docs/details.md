[Back to the README](../README.md)

# Details

## Screens

Rendered by the automated screen tests with demo data.

| | | | |
|---|---|---|---|
| ![What is new since the last version](screenshots/changes.png) | ![A workflow file with its warning](screenshots/workflow-file.png) | ![Choosing a repository](screenshots/picker.png) | ![Settings screen](screenshots/settings.png) |

## Signing in

- **Sign in with GitHub.** The app shows a short code. You enter it on GitHub and approve the RepoUploader GitHub App, choosing all repositories or only the ones you pick.
- **Or use a token.** Paste a GitHub token that can change contents and pull requests on your repositories, change workflows, and read Actions, checks and statuses.

The GitHub App asks to read and change code and pull requests, and to read Actions and check results. It also asks to add and change workflow files.

## What it does

- **Upload a file.** Share it to the app or open it with the app, pick the repository and tap Upload. A file that already exists under the same name is replaced where it lives, and you see what changes first. A new numbered version, such as publish-dev4.yml next to publish-dev3.yml in the same folder, is compared with the one before it. Files go to GitHub as soon as you tap, so in a public repository they can be seen before the pull request opens. The app merges only after at least one check passes. With no checks, it leaves the pull request for you.
- **In the background.** The upload keeps going if you leave the app, and a notification says how it ended.
- **Pinned repositories.** Tap the pin to keep a repository at the top. A lock marks a private repository, a globe a public one.
- **Workflow files.** A workflow file goes to the workflows folder, with the branch it names filled in. It can run with the repository's stored keys as soon as it is uploaded, so the app warns you before you tap. The app waits for the run to pass before it opens the pull request.

## Privacy

- The app talks only to GitHub. Feedback and bug reports go through the GitHub issues page, which opens in your browser.
- Your sign-in and blocked words are stored encrypted with a key held in Android Keystore, and are left out of phone backups.
- Commits use your GitHub no-reply address.
- Blocked words are off by default. When on, a match in a file, file name, or commit message stops the upload before anything is sent. You can type words or import a list: one word per line, or tab-separated lines of level, group, name and pattern, where `ALLOW` lines excuse a match.

## Known limits

- A file can be up to 40 MB.
- Blocked words cannot be found inside compressed files such as zip or APK contents.
- A restart of the phone stops an upload in progress. Check the repository on GitHub if that happens.

## Building

JDK 21 and the Android SDK, then `./gradlew testDebugUnitTest assembleDebug`.
