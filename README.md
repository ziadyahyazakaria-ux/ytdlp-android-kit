# ytdlp-launcher-android

مكتبة أندرويد تشغّل **yt-dlp** كعملية فرعية على مفسّر **CPython** مضمَّن، بديلًا عن ربط مكتبة
`youtubedl-android` (رخصة GPL-3.0) داخل التطبيق. المكتبة تملِك الكود والملفات الثنائية التي
يحتاجها التشغيل معًا، فأي تطبيق يضمّها يحصل على المحرّك كاملًا: المفسّر، والمكتبة القياسية،
و yt-dlp، و QuickJS، و ffmpeg/ffprobe.

## الرخصة

| المكوّن | الرخصة | المصدر |
| --- | --- | --- |
| كود هذه المكتبة | MIT | ملف `LICENSE` |
| yt-dlp | Unlicense | إصدار yt-dlp الرسمي، يُشغَّل كسكربت بايثون |
| CPython | PSF-2.0 | يُبنى بـ `scripts/build-cpython-android.sh` |
| QuickJS (quickjs-ng) | MIT | يُبنى بـ `scripts/build-quickjs-android.sh` |
| FFmpeg / ffprobe | LGPL-2.1-or-later | يُبنى بـ `scripts/build-ffmpeg-lgpl.sh` مع تعطيل مكوّنات GPL |

لا شيء برخصة GPL-3.0 يُربَط داخل التطبيق، فيمكن توزيع التطبيق مغلق المصدر.

## واجهة الاستخدام العامة

خمس دوال فقط، كلها في الصنف `com.example.engine.ytdlp.YtDlp`، وما عداها من الأنواع العامة
هو الطلب والبيانات:

| الدالة | عملها |
| --- | --- |
| `initialize()` | تجهّز المحرّك مرة واحدة، وترمي `YtDlpException` إذا كان جزء ناقصًا |
| `version()` | ترجع إصدار yt-dlp الذي يبلّغ عنه المفسّر |
| `extractInfo(url, cacheDir, fallbackYoutubeClients)` | ترجع بيانات الرابط بصيغة `YtDlpInfo` |
| `download(request, onProgress)` | تنفّذ تنزيلًا واحدًا وتبلّغ التقدّم سطرًا بسطر |
| `cancel(taskId)` و `cancelAll()` | توقف التنزيلات الجارية |

```kotlin
val ytDlp = YtDlp(context, logger)   // المُسجِّل اختياري
ytDlp.initialize()

val info = ytDlp.extractInfo(url, cacheDir)

ytDlp.download(
  YtDlpDownloadRequest(
    taskId = "task-1",
    url = url,
    formatSelector = "bestvideo[height<=?720]+bestaudio/best",
    outputTemplate = dir + "/%(title)s.%(ext)s",
    cacheDir = cacheDir,
    concurrentFragments = 4,
    mergeOutputFormat = "mp4",
  ),
) { percent, etaSeconds, line ->
  // نسبة التقدّم، والوقت المتبقي، وسطر yt-dlp كما هو
}
```

`YtDlpException.kind` واحدة من `RUNTIME_UNAVAILABLE` أو `EXECUTION_FAILED` أو `TIMEOUT` أو
`BAD_OUTPUT`، ورسالته هي سطر خطأ yt-dlp نفسه، فيستطيع التطبيق تحويله إلى رموز الأخطاء عنده
دون أن يفقد النص الأصلي.

## بنية المستودع

```
launcher/                         وحدة مكتبة أندرويد
  src/main/java/com/example/engine/ytdlp/
    YtDlp.kt                      الواجهة العامة
    YtDlpRuntime.kt               تحديد المسارات، فكّ الأصول، بيئة العملية الفرعية
    YtDlpProcessRunner.kt         التشغيل، التقدّم، JSON، stderr، رموز الخروج، الإنهاء
    YtDlpArguments.kt             قائمة خيارات yt-dlp
    YtDlpJson.kt                  نماذج مخرجات --dump-single-json
  src/main/assets/python/         المكتبة القياسية (تُملأ بالسكربت)
  src/main/assets/ytdlp/          إصدار yt-dlp (يُملأ بالسكربت)
  src/main/jniLibs/               الملفات التنفيذية (تُملأ بالسكربتات الثلاثة)
scripts/                          سكربتات بناء CPython و QuickJS و FFmpeg
native/python-launcher/           مدخل C الذي يُشحَن باسم libpython3_exec.so
docs/ytdlp-migration.md           الشرح الكامل والتفاصيل
```

## المتطلبات

- `minSdk` 24 أو أحدث.
- في التطبيق المستهلك: `android:extractNativeLibs="true"` و
  `packaging { jniLibs { useLegacyPackaging = true } }`، لأن الملفات التنفيذية يجب أن
  تُستخرَج إلى مجلد المكتبات الأصلية حتى يمكن تشغيلها.
- الأصول و`jniLibs` الخاصة بالمكتبة تُدمَج في APK التطبيق تلقائيًا، فلا تترك نسخًا منها في
  التطبيق نفسه.

## كيف يستهلكها التطبيق

المستودع خاص، فلا يوجد أثر على Maven أو JitPack. التطبيق يضمّه كبناء مركّب (composite build)،
ويستلزم ذلك استنساخ المستودعين جنبًا إلى جنب:

```
workspace/
  LOADERS/                 التطبيق
  ytdlp-launcher-android/  هذه المكتبة
```

وفي `settings.gradle.kts` عند التطبيق:

```kotlin
val ytdlpLauncherDir = providers.gradleProperty("ytdlpLauncherDir")
  .getOrElse("../ytdlp-launcher-android")

includeBuild(ytdlpLauncherDir) {
  dependencySubstitution {
    substitute(module("com.example:ytdlp-launcher")).using(project(":launcher"))
  }
}
```

المسار خاصية Gradle، فيمكن تغييره بـ `-PytdlpLauncherDir=/absolute/path` أو من
`gradle.properties`. لا يوجد في هذه المكتبة ملف Gradle wrapper خاص بها؛ في البناء المركّب
يبنيها Gradle الخاص بالتطبيق.

## بناء الملفات الثنائية

الملفات الثنائية ليست في المستودع، وتحتاج إلى Android NDK ومساحة قرص بعدة جيجابايت:

```bash
export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/27.0.12077973   # r26 أو أحدث

bash scripts/build-cpython-android.sh     # المفسّر + المكتبة القياسية + yt-dlp
bash scripts/build-quickjs-android.sh     # QuickJS
bash scripts/build-ffmpeg-lgpl.sh         # FFmpeg برخصة LGPL فقط

cd ../LOADERS && ./gradlew :app:assembleDebug
```

السكربتات تأتي دون بت التنفيذ، فإما أن تُشغَّل بـ `bash` كما فوق، أو `chmod +x scripts/*.sh`
مرة واحدة.

## تحديث yt-dlp وقت التشغيل

المكتبة تقرأ أولًا الملف
`noBackupFilesDir/youtubedl-android/yt-dlp/yt-dlp`، وهو المسار نفسه الذي كان يستخدمه
`youtubedl-android`، فيبقى مسار التحديث والتحقّق والرجوع في التطبيق كما هو دون أي تعديل. وإذا لم
يوجد، تستخدم النسخة المرفقة في الأصول. المكتبة لا تحدّث نفسها أبدًا: لا يوجد `-U` ولا
`--update` في قائمة الخيارات.

## ما لم يُختبر

لم يُبنَ شيء هنا ولم يُشغَّل: لا يوجد NDK ولا جهاز، ولم يُنفَّذ أي بناء Gradle. الكود قُرئ
ورُوجع بالقراءة لا بالترجمة، والسكربتات تثبّت الإصدارات والأعلام لكنها لم تُنفَّذ. أول
`assembleDebug` على جهازك هو الاختبار الحقيقي.
