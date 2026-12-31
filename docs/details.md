[Back to the README](../README.md)

# Details

## Screens

Rendered by the automated screen tests with demo data.

| | | | |
|---|---|---|---|
| ![The changes before uploading](screenshots/changes.png) | ![A workflow file with its warning](screenshots/workflow-file.png) | ![Choosing a repository](screenshots/picker.png) | ![Settings screen](screenshots/settings.png) |

## Signing in

- **Sign in with GitHub.** The app shows a short code. You enter it on GitHub and approve the RepoUploader GitHub App, choosing all repositories or only the ones you pick.
- **Or use a token.** Paste a GitHub token that can change contents and pull requests on your repositories, change workflows, and read Actions, checks and statuses.

The GitHub App asks to read and change code and pull requests, and to read Actions and check results. It also asks to add and change workflow files.

## What it does

- **Upload a file.** Share it to the app, pick the repository and tap Upload and merge. A file that already exists under the same name is replaced where it lives; you can change the folder or branch. Files go to GitHub as soon as you tap, so in a public repository they can be seen before the pull request opens. The app merges only after at least one check passes, then lists the files that changed. With no checks, it leaves the pull request for you.
- **Workflow files.** A workflow file goes to the workflows folder, with the branch it names filled in. It can run with the repository's stored keys as soon as it is uploaded, so the app warns you before you tap. The app waits for the run to pass before it opens the pull request.
- **Releases.** Pick a new tag. You check the repository, commit, notes and file list, then the app creates a draft release, uploads the files and reads the draft back. The draft is private while it fills, but GitHub has no way to lock it: anyone with write access to the repository could publish it early, which in a public repository shows the files to everyone, so you are asked to agree to that first. The app stops uploading if it sees the draft was published. You check it and publish it on GitHub. File names cannot have spaces.
- **Workflows.** Pick one and the app opens its page on GitHub, where you run it.

## Privacy

- The app talks only to GitHub. Feedback and bug reports go through the GitHub issues page, which opens in your browser.
- Your sign-in and blocked words are stored encrypted with a key held in Android Keystore, and are left out of phone backups.
- Commits use your GitHub no-reply address.
- Blocked words are off by default. When on, a match in a file, file name, commit message or release text stops the publish before anything is sent. You can type words or import a list: one word per line, or tab-separated lines of level, group, name and pattern, where `ALLOW` lines excuse a match.

## Known limits

- A file in a commit can be up to 40 MB. Attach bigger files to a release.
- Blocked words cannot be found inside compressed files such as zip or APK contents.
- Keep the app open while a publish is running.

## Building

JDK 21 and the Android SDK, then `./gradlew testDebugUnitTest assembleDebug`.
