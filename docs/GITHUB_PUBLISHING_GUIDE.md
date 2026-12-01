# Publish FileTooFast on GitHub (step by step)

## A. Create the public repository

1. Sign in to GitHub.
2. Select **New repository**.
3. Repository name: `FileTooFast`.
4. Choose **Public**.
5. Do not initialize it with a README, `.gitignore` or license (the supplied project already contains these project files; no project license has been chosen yet).
6. Create the repository.

## B. Upload the project

Recommended for a first-time publisher: use GitHub Desktop.

1. Download and install GitHub Desktop from `https://desktop.github.com/`.
2. Extract `FileTooFast-GitHub-Repository.zip` to a normal folder on your computer.
3. In GitHub Desktop, choose **File → Add Local Repository**. If the extracted folder is not a Git repository yet, choose the option to create a repository there (or use **Create a New Repository** and select that folder).
4. Make sure the repository's local folder is the extracted project folder and that `README.md`, `app/`, `build.gradle.kts` and `.github/` are at its root.
5. Commit the initial files with a message such as `Add FileTooFast Android project`.
6. Select **Publish repository** and confirm that **Keep this code private** is unchecked. Publish it to GitHub.

You can also upload the project files through Git if you already use Git. Do not upload the 70 MB APK into the repository's normal source history; attach it to a Release instead.

## C. Attach the APK to a Release

1. Open your new GitHub repository in a browser.
2. Select **Releases** → **Draft a new release**.
3. Create a new tag: `v1.6.3`.
4. Release title: `FileTooFast v1.6.3`.
5. In the release description, paste the contents of `RELEASE_NOTES_v1.6.3.md`.
6. Attach these two files from the release-assets folder:
   - `FileTooFast-v1.6.3.apk`
   - `FileTooFast-v1.6.3-SHA256.txt`
7. Select **Publish release**.

## D. Update the README download link

The README uses `YOUR_GITHUB_USERNAME` as a placeholder. Replace it with your actual GitHub username in the two Releases links, then commit the README update.

After that, anyone can open the public repository and use **Releases → FileTooFast v1.6.3 → FileTooFast-v1.6.3.apk** to download the app.

## E. Check the build workflow

The repository includes `.github/workflows/build-apk.yml`. After pushing a commit:

1. Open **Actions**.
2. Select **Build Phone File Server APK**.
3. Open the latest run and wait for it to finish successfully.
4. Download the `PhoneFileServer-debug-apk` artifact from the run summary.

The Actions artifact is temporary (14 days). The Release asset is the permanent public download.
