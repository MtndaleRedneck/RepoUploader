[Back to the README](../README.md)

# Details

## Signing in

- **Sign in with GitHub.** The app shows a short code. You enter it on GitHub and approve the RepoUploader GitHub App, choosing all repositories or only the ones you pick.
- **Or use a token.** Paste a GitHub token that can change contents, pull requests, actions and workflows on your repositories.

The GitHub App asks to read and change code, pull requests, Actions and workflow files, and to read check results.

## What it does

- **Upload a file.** Pick a repository and folder, see what changes, then open a pull request. The app makes a temporary branch and waits for the checks. You review and merge the pull request on GitHub. The app never changes the main branch.
- **Releases.** Create a release with files attached, under a new tag. It stays a draft until its files are in. To change an existing release, use GitHub.
- **Workflows.** Run any workflow that allows a manual start. If the repository changed since you opened it, choose it again.

## Privacy

- The app talks only to GitHub.
- Your sign-in and blocked words are stored encrypted with a key held in Android Keystore, and are left out of phone backups.
- Commits use your GitHub no-reply address.
- Blocked words are off by default. When on, a match in a file, file name, commit message or release text stops the publish before anything is sent. You can type words or import a list: one word per line, or tab-separated lines of level, group, name and pattern, where `ALLOW` lines excuse a match.

## Known limits

- A file in a commit can be up to 40 MB. Attach bigger files to a release.
- Blocked words cannot be found inside compressed files such as zip or APK contents.
- Keep the app open while a publish is running.

## Building

JDK 21 and the Android SDK, then `./gradlew testDebugUnitTest assembleDebug`.
