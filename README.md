# ytdlp-android-kit

مكتبة أندرويد تشغّل `yt-dlp` كعملية فرعية باستخدام CPython مضمّن. كود المكتبة مرخّص بموجب MIT. لا تربط المكتبة `youtubedl-android` ذات رخصة GPL-3.0 داخل التطبيق. لكل مكوّن مضمّن رخصته الخاصة، كما هو موضح أدناه.

## التراخيص

| المكوّن | الرخصة | المصدر أو طريقة البناء |
| --- | --- | --- |
| كود هذه المكتبة | MIT | ملف `LICENSE` |
| `yt-dlp` | Unlicense | الإصدار الرسمي، يُشغَّل كسكربت Python |
| CPython | PSF-2.0 | `scripts/build-cpython-android.sh` |
| QuickJS (quickjs-ng) | MIT | `scripts/build-quickjs-android.sh` |
| FFmpeg و`ffprobe` | LGPL-2.1-or-later | `scripts/build-ffmpeg-lgpl.sh` مع تعطيل مكوّنات GPL |

راجع تراخيص كل مكوّن قبل توزيعه، ولا تعتبر هذه القائمة استشارة قانونية.

## بنية الوحدات والملفات

```text
launcher/                         وحدة مكتبة أندرويد
  build.gradle.kts
  src/main/AndroidManifest.xml
  src/main/java/com/example/engine/ytdlp/
    YtDlp.kt                      الواجهة العامة
    YtDlpRuntime.kt               المسارات وفكّ الأصول وبيئة العملية الفرعية
    YtDlpProcessRunner.kt         التشغيل والتقدّم وJSON وstderr والإلغاء
    YtDlpArguments.kt             خيارات yt-dlp
    YtDlpJson.kt                  نماذج مخرجات --dump-single-json
  src/main/assets/python/         المكتبة القياسية، يضيفها سكربت البناء
  src/main/assets/ytdlp/          إصدار yt-dlp، يضيفه سكربت البناء
  src/main/jniLibs/               الملفات التنفيذية، تضيفها سكربتات البناء
scripts/
  build-cpython-android.sh
  build-quickjs-android.sh
  build-ffmpeg-lgpl.sh
native/python-launcher/           مدخل C الذي يُشحَن باسم libpython3_exec.so
docs/ytdlp-migration.md           تفاصيل النقل والبناء
```

الأصول والملفات التنفيذية غير موجودة في المستودع؛ تملؤها سكربتات البناء محليًا. الحد الأدنى هو `minSdk 24`.

## الواجهة العامة

الواجهة في `com.example.engine.ytdlp.YtDlp`:

- `initialize()` يجهّز المحرّك، ويرمي `YtDlpException` عند غياب مكوّن مطلوب.
- `version(): String?` يعيد إصدار yt-dlp الذي يبلّغ عنه المفسّر.
- `extractInfo(url, cacheDir, fallbackYoutubeClients)` يعيد `YtDlpInfo`.
- `download(request, onProgress): Int` ينفّذ تنزيلًا واحدًا ويعيد رمز الخروج. يستقبل `onProgress` النسبة والوقت المتبقي والسطر كما أخرجه yt-dlp.
- `cancel(taskId)` و`cancelAll()` يوقفان التنزيل الجاري أو كل التنزيلات.

الأنواع العامة تشمل `YtDlpException`, `YtDlpLogger`, `YtDlpDownloadRequest`, `YtDlpInfo` و`YtDlpFormat`. قيم `YtDlpException.kind` هي `RUNTIME_UNAVAILABLE`, `EXECUTION_FAILED`, `TIMEOUT` أو `BAD_OUTPUT`.

مثال مختصر:

```kotlin
val ytDlp = YtDlp(context, logger) // logger اختياري
ytDlp.initialize()

val info = ytDlp.extractInfo(url, cacheDir)

ytDlp.download(
    YtDlpDownloadRequest(
        taskId = "task-1",
        url = url,
        formatSelector = "bestvideo[height<=?720]+bestaudio/best",
        outputTemplate = outputDir + "/%(title)s.%(ext)s",
        cacheDir = cacheDir,
        concurrentFragments = 4,
        mergeOutputFormat = "mp4",
    ),
) { percent, etaSeconds, line ->
    // نسبة التقدّم والوقت المتبقي وسطر yt-dlp
}
```

## استخدامها من تطبيق أندرويد آخر

هذا المستودع يوفّر المكتبة عبر بناء Gradle مركّب محلي. استنسخها بجوار مجلد التطبيق:

```bash
git clone https://github.com/ziadyahyazakaria-ux/ytdlp-android-kit.git
```

يكون ترتيب المجلدات مثل الآتي:

```text
workspace/
  your-app/
  ytdlp-android-kit/
```

في `settings.gradle.kts` داخل التطبيق، أضف إعداد البناء المركّب. قيمة الخاصية الافتراضية تتوقع أن يكون مجلدا التطبيق والمكتبة متجاورين:

```kotlin
val ytdlpLauncherDir = providers.gradleProperty("ytdlpLauncherDir")
    .getOrElse("../ytdlp-android-kit")

includeBuild(ytdlpLauncherDir) {
    dependencySubstitution {
        substitute(module("com.example:ytdlp-launcher"))
            .using(project(":launcher"))
    }
}
```

ثم أضف الاعتماد إلى `app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.example:ytdlp-launcher:1.0.0")
}
```

إذا وضعت المكتبة في مكان آخر، مرّر مسارها المطلق عند البناء، أو عيّن `ytdlpLauncherDir` في `gradle.properties`:

```bash
./gradlew -PytdlpLauncherDir=/absolute/path/to/ytdlp-android-kit :app:assembleDebug
```

## بناء الملفات المطلوبة

تحتاج سكربتات البناء إلى Android NDK r26 أو أحدث ومساحة قرص كافية. شغّلها من مجلد المكتبة. الملفات الثنائية لا تُحفظ في Git، والسكربتات تعمل عبر `bash` لأنها لا تأتي ببت التنفيذ:

```bash
export ANDROID_NDK_HOME="$HOME/Android/Sdk/ndk/27.0.12077973"
cd ytdlp-android-kit
bash scripts/build-cpython-android.sh
bash scripts/build-quickjs-android.sh
bash scripts/build-ffmpeg-lgpl.sh
cd ../your-app
./gradlew :app:assembleDebug
```

إذا كان مسار NDK عندك مختلفًا، استخدم مساره الفعلي في `ANDROID_NDK_HOME`. إذا غيّرت اسم مجلد التطبيق أو مكانه، عدّل أمر `cd` والمسار `ytdlpLauncherDir` بما يطابق ترتيب مجلداتك. لا يحتوي هذا المستودع على Gradle Wrapper مستقل؛ في البناء المركّب يستخدم Gradle الخاص بالتطبيق.

في التطبيق المستهلك، يلزم `android:extractNativeLibs="true"` و:

```kotlin
android {
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}
```

تُدمج أصول المكتبة وملفات `jniLibs` في APK التطبيق؛ لا تضف نسخًا أخرى منها إلى التطبيق.

## تحديث yt-dlp وقت التشغيل

تقرأ المكتبة أولًا `noBackupFilesDir/youtubedl-android/yt-dlp/yt-dlp`، وهو المسار الذي يستخدمه التطبيق الحالي للتحديث. إذا لم يوجد الملف هناك، تستخدم النسخة المضمّنة في الأصول. المكتبة لا تحدّث yt-dlp بنفسها ولا تضيف `-U` أو `--update` إلى خيارات التشغيل.

## حالة البناء

لم يُنفّذ بناء Android أو Gradle هنا. شغّل سكربتات البناء ثم `:app:assembleDebug` للتحقق في بيئتك.
