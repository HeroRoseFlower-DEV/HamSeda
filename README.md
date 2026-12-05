# هم‌صدا | HamSeda

<p align="center">
  <a href="#فارسی">🇮🇷 فارسی</a>
  &nbsp;·&nbsp;
  <a href="#english">🇬🇧 English</a>
</p>

---

## فارسی

<p dir="rtl" align="right">
<strong>هم‌صدا</strong> یک واکی‌تاکی آفلاین برای اندروید است. با آن می‌توانید دو گوشی را مستقیماً به هم وصل کنید و بدون اینترنت، سرور یا حساب کاربری با هم صحبت کنید.
</p>

### چه امکاناتی دارد؟

- **گفتگوی فشاری (Push-to-talk):** دکمهٔ صحبت را نگه دارید و حرف بزنید؛ با رهاکردن آن، ارسال صدا متوقف می‌شود.
- **اتصال مستقیم با Wi‑Fi Direct:** بدون نیاز به مودم یا شبکهٔ اینترنت.
- **اتصال بلوتوث:** برای گوشی‌هایی که Wi‑Fi Direct در دسترس نیست یا ترجیح می‌دهید از بلوتوث استفاده کنید.
- **صدای Opus:** برای انتقال بهینهٔ صدا.
- **جفت‌سازی امن:** در اولین اتصال، کد شش‌رقمی نمایش‌داده‌شده روی هر دو گوشی را با هم مقایسه کنید.
- **گفتگوی متنی آفلاین:** پیام‌های رمزنگاری‌شده، صف ارسال، وضعیت تحویل و خوانده‌شدن و نشانگر تایپ.
- **ابزارهای گفتگو:** پاسخ به پیام، واکنش ایموجی، جست‌وجو، کپی متن و سنجاق/ذخیرهٔ محلی روی همان گوشی.
- **کارکرد بدون اینترنت:** برای برقراری تماس نیازی به ثبت‌نام یا اتصال به سرویس آنلاین نیست.

### مشخصات نسخهٔ فعلی

| مشخصات | مقدار |
|---|---:|
| نسخهٔ نمایشی برنامه (`versionName`) | `1.2` |
| کد نسخه (`versionCode`) | `3` |
| پروتکل ارتباطی سیم (`Protocol.VERSION`) | `6` |
| نرخ هدف Opus (`DEFAULT_BITRATE_BPS`) | `32_000 bps` |
| Android Gradle Plugin | `9.5.2` |
| Gradle Wrapper | `9.9.2` |

### چه چیزهایی لازم است؟

- هر دو گوشی باید اندروید **۸ یا بالاتر** داشته باشند.
- هم‌صدا باید روی هر دو گوشی نصب باشد.
- گوشی‌ها باید از دست‌کم یکی از روش‌های اتصال پشتیبانی کنند.
- برای شروع، مجوزهای درخواستی برنامه، از جمله دسترسی به میکروفون و دستگاه‌های نزدیک، را فعال کنید.

### چند نکته

- هم‌صدا برای ارتباط مستقیم بین **دو گوشی** طراحی شده است؛ شبکهٔ مش یا گوشی واسطه ندارد.
- در اندروید ۸ و ۹، انتخاب کانال Wi‑Fi در اختیار سیستم‌عامل است؛ بنابراین محدودکردن و بررسی باند ۲٫۴ گیگاهرتز در این نسخه‌ها ممکن نیست.
- برد و کیفیت صدا به گوشی‌ها، نسخهٔ اندروید و شرایط محیط بستگی دارد و مقدار ثابتی برای آن تضمین نمی‌شود.
- هم‌صدا جایگزین تجهیزات ارتباطی اضطراری یا سامانه‌های دارای تضمین دسترس‌پذیری نیست.

### دریافت هم‌صدا

برای دیدن نسخه‌های منتشرشده، به صفحهٔ [انتشارها در گیت‌هاب](https://github.com/HeroRoseFlower-DEV/HamSeda/releases) سر بزنید. اگر هنوز نسخه‌ای در آنجا منتشر نشده باشد، یعنی فایل نصب رسمی در دسترس نیست.

### بازخورد و گزارش مشکل

اگر با مشکلی روبه‌رو شدید یا پیشنهادی دارید، آن را در بخش [Issues](https://github.com/HeroRoseFlower-DEV/HamSeda/issues) ثبت کنید. اگر ممکن است، مدل گوشی، نسخهٔ اندروید و روش اتصال را هم بنویسید.

### مجوز

هم‌صدا تحت مجوز [Apache License 2.0](LICENSE) منتشر شده است.

---

## English

**HamSeda** is an offline walkie-talkie app for Android. It connects two phones directly, so you can talk without an internet connection, an online account, or a central server.

### What you can do

- **Push-to-talk:** Hold the talk button while speaking. Release it to stop transmitting.
- **Wi‑Fi Direct:** Connect phones directly, with no router or internet access required.
- **Bluetooth:** Use Bluetooth when Wi‑Fi Direct is unavailable or not the preferred option.
- **Opus audio:** Efficient audio encoding for voice communication.
- **Secure pairing:** On the first connection, compare the six-digit code shown on both phones before continuing.
- **Offline text chat:** Encrypted messages, queued delivery, sent/delivered/read states, and typing indicators.
- **Chat tools:** Reply, emoji reactions, chat search, copy text, and local-only pinned/saved messages.
- **Works offline:** No sign-up or online service is needed to start a conversation.

### What you need

- Android **8.0 or later** on both phones.
- HamSeda installed on both devices.
- Support for at least one of the available connection methods.
- The permissions requested by the app, including microphone and nearby-device access.

### A few things to know

- HamSeda is designed for a **direct connection between two phones**. It does not use mesh networking or relay devices.
- On Android 8 and 9, Wi‑Fi channel selection is handled by the operating system. The app cannot reliably enforce or verify the 2.4 GHz band on those versions.
- Range and audio quality depend on the phones, Android versions, and surrounding conditions. No fixed range or quality level is guaranteed.
- HamSeda is not a replacement for emergency communication equipment or systems with guaranteed availability.

### Get HamSeda

Check the [GitHub Releases page](https://github.com/HeroRoseFlower-DEV/HamSeda/releases) for published versions. If no release is listed, an official installable build is not currently available there.

### Feedback and bug reports

Found a problem or have an idea? Open an [Issue](https://github.com/HeroRoseFlower-DEV/HamSeda/issues). If possible, include your phone model, Android version, and connection method.

### License

HamSeda is released under the [Apache License 2.0](LICENSE).
