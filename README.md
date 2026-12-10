# Close Read: Android app

A reading app for single pieces from books and anthologies. Each session suggests a random piece. Before you read it, you log what you think the piece is interested in. You can highlight text, comment on highlights, take notes and look back over your log.

## Get the APK without installing anything (GitHub)

1. Create a new **private** repository on github.com.
2. Upload the contents of this folder: on the repo page, choose **Add file → Upload files** and drag everything in, including the hidden `.github` folder. If the upload skips `.github`, create the file `.github/workflows/build-apk.yml` by hand and paste in its contents.
3. Open the **Actions** tab. The "Build APK" run starts on its own and takes about 3–5 minutes.
4. Open the finished run and download **close-read-apk** under *Artifacts*. Unzip it to get `app-debug.apk`.
5. Copy the APK to your phone (Google Drive works) and tap it. Android asks you to allow installs from that app once.

## Or build it in Android Studio

Open this folder in Android Studio, wait for the Gradle sync to finish, then choose **Run ▶** with your phone connected. You can also use **Build → Build APK(s)**.

## Notes

- **Books:** tap "load an epub". The system picker shows Google Drive next to the files on your phone. Each book is saved inside the app after the first load.
- **Saving to Google Drive:** in the app, open **Settings → Storage → Create file in Drive**. In the picker, open the menu (☰), choose **Drive**, go to your Close Read folder and tap **Save**. From then on, every guess, highlight and note is saved to that file automatically, with a copy kept on the phone. On another phone, choose **Use existing file** and pick the same file to continue where you left off. The Google Drive app must be installed and signed in.
- **Backups:** **Settings → Export backup** saves a one-off copy, and **Import backup** merges one back in.
- **Changing the app:** all of the app is in `app/src/main/assets/www/index.html`. Edit it and rebuild.
