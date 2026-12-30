[Back to the README](../README.md)

# Details

Everything here describes the plan. The app is not built yet.

## Screens

Screenshots will be added with the first build.

## How it will work

- You create a fine-grained GitHub token once, limited to the repositories you choose, and paste it into the app.
- You share a file to the app, pick the repository, and see a preview before anything is sent.
- Publishing goes through a temporary branch and a pull request, so branch protection and checks still apply.
- The app will also create releases, attach files to them, and run workflows.

## Privacy

- The token is to be stored encrypted on the phone with a key held in Android Keystore.
- The app is to talk only to GitHub.
- Commits are to use your GitHub no-reply address.
- An optional list of words you choose, kept on the phone, will stop an upload that contains one of them.

## Known limits

Not released yet.

## Building

Build steps will be added with the app code.
