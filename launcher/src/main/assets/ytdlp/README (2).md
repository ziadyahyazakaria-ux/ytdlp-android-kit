# yt-dlp asset

`scripts/build-cpython-android.sh` (or the manual step in `docs/ytdlp-migration.md`) places
the official yt-dlp release here as a file named `yt-dlp`.

It is a Python zipapp published by the yt-dlp project under the Unlicense. The library
unpacks it into `files/ytdlp-bundled/` and runs it with the bundled interpreter.

Runtime updates do not touch this copy. They are written to
`noBackupFilesDir/youtubedl-android/yt-dlp/yt-dlp` by the app's component updater, and the
library prefers that file when it exists and looks like a yt-dlp release.
