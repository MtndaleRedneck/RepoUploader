## RepoUploader 1.3.2

### Fixed
- If deleting the upload branch fails, you can try again.
- A recent upload cut off by a lost connection now says Unfinished instead of Left open.

## RepoUploader 1.3.1

### Fixed
- Android no longer offers RepoUpload as a way to open app install files (APKs). "Open with" now lists it for supported text file types only; anything else can still be sent with Share.

## RepoUploader 1.3

### Added
- A branch name field for workflow files, filled in from the file, with a warning if the workflow would not run.
- After a merge: how the runs ended, links to the pull request and run, and a button to delete the upload branch.
- A status on each recent upload.

### Improved
- The top bar and main button scroll with the page.
- Time left while uploading, based on the last upload to that repository.
- File previews wrap instead of cutting lines off.
- A cleaner sign-out popup.

### Fixed
- Workflow files that also listed the main branch got a random branch name.

## RepoUploader 1.2

Simpler uploading: share or open a file, pick the repository, tap Upload. Releases and running workflows were removed from the app.

### Added
- Uploads finish in the background, with a notification.
- Open a file directly with the app.
- Pin repositories to the top of the list.
- A progress bar while uploading.
- A look inside the file before it goes, with what changed since the previous version.
- Your last three uploads on the main screen.

### Improved
- Private and public repositories are marked with a lock or globe and in words.
- A simpler main screen.
