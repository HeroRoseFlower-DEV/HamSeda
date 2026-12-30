<p align="center">
  <img src="./app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="128" alt="HamSeda app icon">
</p>

<h1 align="center">هم‌صدا | HamSeda</h1>

<p align="center">
  <strong>دو گوشی، یک ارتباط مستقیم؛ بدون اینترنت، سرور یا حساب کاربری.</strong>
</p>

<p align="center">
  <a href="#فارسی">🇮🇷 فارسی</a>
  &nbsp;·&nbsp;
  <a href="#english">🇬🇧 English</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/Connection-Wi--Fi%20Direct%20%7C%20Bluetooth-356AE6" alt="Wi-Fi Direct and Bluetooth">
  <img src="https://img.shields.io/badge/License-Apache%202.0-blue" alt="Apache License 2.0">
</p>

---

## فارسی

<p dir="rtl" align="right">
<strong>هم‌صدا</strong> یک برنامهٔ ارتباطی آفلاین و دونفره برای اندروید است؛ ترکیبی از واکی‌تاکی صوتی و پیام‌رسان متنی که گوشی‌ها را مستقیماً به هم متصل می‌کند. ارتباط از طریق Wi‑Fi Direct یا بلوتوث برقرار می‌شود و به مودم، اینترنت، سرور، حساب کاربری یا گوشی واسطه نیاز ندارد.
</p>

### چه امکاناتی دارد؟

- **مکالمهٔ فشاری (Push-to-talk):** دکمهٔ صحبت را نگه دارید و حرف بزنید؛ با رهاکردن آن، ارسال صدا متوقف می‌شود.
- **گفت‌وگوی متنی:** پیام بفرستید، پاسخ دهید، واکنش ایموجی ثبت کنید و تاریخچهٔ گفت‌وگو را جست‌وجو کنید.
- **وضعیت پیام‌ها:** نشانگر تایپ و رسیدهای تحویل و خوانده‌شدن پیام‌ها.
- **مدیریت پیام‌ها:** کپی، سنجاق‌کردن، ذخیره و حذف محلی پیام‌ها. سنجاق، ذخیره و حذف به همان گوشی محدود است و با دستگاه مقابل همگام نمی‌شود.
- **پیوست‌های گفت‌وگو:** ارسال تصویر و فایل درون گفت‌وگوی متنی، با سقف ۸ مگابایت برای هر فایل.
- **انتقال فایل LocalSend:** در اتصال Wi‑Fi Direct و پس از جفت‌سازی، می‌توانید تا ۳۲ فایل را در هر نوبت با پروتکل LocalSend نسخهٔ ۲٫۲ بفرستید. این مسیر سقف ۸ مگابایتی پیوست‌های گفت‌وگو را ندارد و اندازهٔ فایل عملاً به فضای ذخیره‌سازی و پایداری اتصال محدود است. انتقال از طریق HTTPS با احراز هویت متقابل TLS (mTLS) انجام می‌شود؛ گواهی هر گوشی در همان نشست جفت‌شده مبادله و سنجاق (pin) می‌شود. گیرنده پیش از شروع انتقال، فهرست فایل‌ها را می‌بیند و باید دریافت آن‌ها را تأیید کند (می‌تواند فقط بخشی از فایل‌ها را بپذیرد یا کل پیشنهاد را رد کند)؛ تا پیش از تأیید، هیچ داده‌ای از فایل ارسال نمی‌شود. فایل‌های دریافتی پس از بررسی SHA-256 در پوشهٔ Downloads یا پوشه‌ای که در تنظیمات انتخاب کرده‌اید ذخیره می‌شوند. انتقال LocalSend فقط روی Wi‑Fi Direct کار می‌کند و روی بلوتوث در دسترس نیست.
- **دو روش اتصال:** Wi‑Fi Direct برای ارتباط مستقیم و Bluetooth Classic به‌عنوان روش جایگزین.
- **صدای Opus:** فشرده‌سازی بهینهٔ صدا برای ارتباط صوتی.
- **جفت‌سازی قابل‌بررسی:** در نخستین اتصال، کد شش‌رقمی هر دو گوشی را با هم مقایسه کنید تا هویت طرف مقابل را تأیید کنید.

### شروع کار

۱. برنامه را روی هر دو گوشی اندرویدی نصب کنید.  
۲. مجوزهای درخواستی سیستم‌عامل، از جمله میکروفون و دسترسی‌های لازم برای دستگاه‌های نزدیک را فعال کنید.  
۳. روی هر دو گوشی روش اتصال سازگار را انتخاب و فرایند اتصال را آغاز کنید.  
۴. در نخستین جفت‌سازی، کد شش‌رقمی نمایش‌داده‌شده روی دو گوشی را با یکدیگر تطبیق دهید.  
۵. پس از برقراری اتصال، گفت‌وگوی صوتی یا متنی را شروع کنید.

### سازگاری و محدودیت‌ها

- حداقل نسخهٔ موردنیاز، **Android 8.0 (API 26)** است.
- هم‌صدا برای ارتباط مستقیم بین **دو گوشی** طراحی شده است؛ تماس گروهی، شبکهٔ مش و انتقال از طریق گوشی واسطه ندارد.
- هر دو گوشی باید از نسخه‌های سازگار برنامه با **پروتکل ارتباطی v7** استفاده کنند. نسخه‌های مبتنی بر پروتکل v5 یا v6 با این نسخه سازگار نیستند.
- در Android 8 و 9، انتخاب کانال Wi‑Fi در اختیار سیستم‌عامل و سازندهٔ گوشی است؛ بنابراین برنامه نمی‌تواند در این نسخه‌ها باند ۲٫۴ گیگاهرتز را به‌طور قابل‌اعتماد تحمیل یا بررسی کند.
- برد و کیفیت ارتباط به سخت‌افزار گوشی‌ها، نسخهٔ اندروید، تداخل امواج و محیط بستگی دارد؛ برد ثابتی تضمین نمی‌شود.
- پیاده‌سازی انتقال فایل دارای تست‌های خودکار است، اما آزمون کامل انتقال فایل در اندازه‌های مختلف و قطع‌و‌وصل ارتباط روی دو گوشی واقعی هنوز نیازمند اعتبارسنجی میدانی است.
- هم‌صدا جایگزین تجهیزات ارتباطی اضطراری یا سامانه‌هایی با دسترس‌پذیری تضمین‌شده نیست.

### امنیت و حریم خصوصی

- پس از جفت‌سازی و تأیید کد، ترافیک نشست ارتباطی با رمزنگاری احرازشدهٔ AES-GCM محافظت می‌شود.
- متن پیام‌ها و نام‌های متنی ذخیره‌شده با AES-256-GCM و کلید اختصاصی برنامه در Android Keystore رمزنگاری می‌شوند.
- فایل‌های پیوست گفت‌وگو و تصاویر پروفایل در فضای خصوصی برنامه ذخیره می‌شوند، اما **محتوای این فایل‌ها در حالت ذخیره‌شده توسط هم‌صدا رمزنگاری نمی‌شود**. انتقال آن‌ها در مسیر ارتباطی رمزنگاری‌شده است.
- فایل‌های دریافتی از طریق LocalSend در پوشهٔ Downloads یا پوشهٔ انتخابی شما ذخیره می‌شوند و **در حالت ذخیره‌شده رمزنگاری نمی‌شوند**؛ مسیر انتقال آن‌ها HTTPS با mTLS و گواهی سنجاق‌شدهٔ گوشی جفت‌شده است.
- این پروژه تاکنون ممیزی مستقل امنیتی دریافت نکرده است؛ تست‌های خودکار را نباید معادل گواهی یا ممیزی امنیتی مستقل دانست.

### دریافت برنامه

در حال حاضر هنوز نسخهٔ رسمی و قابل‌نصب در بخش انتشارهای گیت‌هاب قرار نگرفته است. پس از انتشار نسخهٔ عمومی، فایل‌های رسمی از این صفحه در دسترس خواهند بود:

[مشاهدهٔ انتشارهای هم‌صدا در GitHub](https://github.com/HeroRoseFlower-DEV/HamSeda/releases)

### ساخت از کد منبع

برای ساخت نسخهٔ Debug به Android Studio و Android SDK موردنیاز پروژه احتیاج دارید:

~~~bash
git clone https://github.com/HeroRoseFlower-DEV/HamSeda.git
cd HamSeda
./gradlew :app:assembleDebug
~~~

در ویندوز می‌توانید از دستور زیر استفاده کنید:

~~~bat
gradlew.bat :app:assembleDebug
~~~

### بازخورد و گزارش مشکل

برای گزارش باگ یا پیشنهاد قابلیت، یک مورد در بخش [Issues](https://github.com/HeroRoseFlower-DEV/HamSeda/issues) ثبت کنید. ذکر مدل هر دو گوشی، نسخهٔ اندروید، روش اتصال و مراحل بازتولید مشکل به بررسی سریع‌تر کمک می‌کند.

[مشاهدهٔ کد منبع](https://github.com/HeroRoseFlower-DEV/HamSeda) · [گزارش مشکل](https://github.com/HeroRoseFlower-DEV/HamSeda/issues) · [مجوز Apache 2.0](LICENSE)

---

## English

**HamSeda** is an offline, two-phone communication app for Android. It combines push-to-talk voice communication with text messaging and connects two phones directly over Wi‑Fi Direct or Bluetooth. No router, internet connection, account, central server, or relay phone is required.

### Features

- **Push-to-talk voice:** Hold the talk button to transmit; release it to stop.
- **Text conversations:** Send messages, reply, react with emoji, and search chat history.
- **Message status:** Typing indicators and delivery/read receipts.
- **Message actions:** Copy, pin, save, and delete messages locally. Pin/save/delete state stays on the current phone and is not synchronized to the other device.
- **Chat attachments:** Send images and files inside the text conversation, with an 8 MiB limit per file.
- **LocalSend file transfer:** Over a paired Wi‑Fi Direct session, send up to 32 files per offer using the LocalSend v2.2 protocol. This path has no 8 MiB cap — that limit applies only to chat attachments — so file size is bounded in practice by storage space and connection stability. Transfers run over HTTPS with mutual TLS (mTLS): each phone's certificate is exchanged and pinned within the paired session. The receiver sees the file list first and must confirm before anything is sent, and can accept only some of the files or reject the whole offer; no file data moves before that confirmation. Received files are verified against their SHA-256 hash and saved to Downloads, or to a folder you choose in settings. LocalSend transfer works over Wi‑Fi Direct only, not Bluetooth.
- **Direct connections:** Wi‑Fi Direct or Bluetooth Classic.
- **Opus audio:** Efficient voice encoding.
- **Verifiable pairing:** Compare the six-digit code shown on both phones during the first pairing.

### Getting started

1. Install HamSeda on both Android phones.
2. Grant the permissions requested by Android, including microphone and the nearby-device permissions required by the selected transport.
3. Choose a compatible connection method on both phones and start pairing.
4. During first-time pairing, compare the six-digit codes on both screens.
5. Once connected, start a voice or text conversation.

### Compatibility and limitations

- Requires **Android 8.0 (API 26) or later**.
- HamSeda is designed for a **direct connection between two phones**. It does not provide group calls, mesh networking, or relay through other phones.
- Both phones must run compatible builds using **wire protocol v7**. Builds using protocol v5 or v6 are not wire-compatible.
- On Android 8 and 9, Wi‑Fi channel selection is controlled by Android and the device manufacturer. The app cannot reliably enforce or verify the 2.4 GHz band on those versions.
- Range and audio quality depend on the devices, Android versions, radio interference, and the environment. No fixed range is guaranteed.
- File transfer has automated test coverage, but full validation across file sizes and disconnect/reconnect scenarios on two physical phones is still outstanding.
- HamSeda is not a replacement for emergency communication equipment or systems with guaranteed availability.

### Security and privacy

- After pairing and code verification, session traffic is protected by an authenticated AES-GCM connection.
- Message text and stored text labels are encrypted at rest with AES-256-GCM using an app-specific Android Keystore key.
- Chat attachments and profile photos are stored in the app's private storage, but **their file contents are not encrypted at rest by HamSeda**. Their transfer is encrypted in transit.
- Files received via LocalSend are saved to Downloads or your chosen folder and are **not encrypted at rest**; in transit they are protected by HTTPS with mTLS using the paired phone's pinned certificate.
- The project has not undergone an independent security audit. Automated tests should not be presented as independent security certification.

### Get HamSeda

There is no official installable release on GitHub yet. Once a public version is published, it will be available from:

[HamSeda releases](https://github.com/HeroRoseFlower-DEV/HamSeda/releases)

### Build from source

You will need Android Studio and the Android SDK required by the project:

~~~bash
git clone https://github.com/HeroRoseFlower-DEV/HamSeda.git
cd HamSeda
./gradlew :app:assembleDebug
~~~

On Windows, run:

~~~bat
gradlew.bat :app:assembleDebug
~~~

### Feedback and bug reports

Report bugs or request features through [GitHub Issues](https://github.com/HeroRoseFlower-DEV/HamSeda/issues). Include both phone models, Android versions, the connection method, and steps to reproduce the issue whenever possible.

[Source code](https://github.com/HeroRoseFlower-DEV/HamSeda) · [Report an issue](https://github.com/HeroRoseFlower-DEV/HamSeda/issues) · [Apache 2.0 License](LICENSE)
