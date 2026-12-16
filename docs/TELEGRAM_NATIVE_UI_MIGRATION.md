# مهاجرت رابط کاربری هم‌صدا به سورس واقعی Telegram Android

## وضعیت اجرایی مهاجرت (۱۶ دسامبر ۲۰۲۶)

## Direct upstream UI component integration — BackDrawable

The ActionBar's back glyph now uses Telegram's actual `org.telegram.ui.ActionBar.BackDrawable` source at the pinned revision. The source retains Telegram's own Canvas path, arrow/close rotation, frame interpolation and animation timing. Its two required dp/lerp utility calls are redirected to `TelegramUiAndroidUtilities`, a narrow HamSeda shim; the Telegram messenger runtime is not imported. The prior adapted duplicate is removed from the active source tree.

This is the first directly compiled upstream UI primitive. It does not yet constitute the full ActionBar or dialogs/chat page migration.

- **منبع رسمی:** به‌صورت submodule در `vendor/Telegram-Android` روی commit ثابت `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7` ثبت شده است.
- **زیرساخت دریافت منبع:** GitHub Actions submodule را دریافت و revision و وجود سورس‌های اصلی Dialogs، Chat، ActionBar و Composer را بررسی می‌کند.
- **مرز داده و عملیات:** رابط Java با نام `TelegramUiDataSource` و پیاده‌سازی Kotlin آن، مدل‌های گفت‌وگو/پیام/پروفایل و عملیات پیام، پیوست، خواندن، وضعیت آنلاین و تایپ را به `MessagingEngine` هم‌صدا متصل می‌کند.
- **تست نگاشت:** تست واحد برای تبدیل مدل‌های هم‌صدا به مدل‌های UI اضافه شده است.

**محدودیت فعلی:** مراحل انتقال runtime صفحات هنوز کامل نیستند. سورس واقعی `DialogsActivity`، `ChatActivity` و `ChatActivityEnterView` در منبع پین‌شده موجود است، اما صفحه‌های فعال برنامه هنوز از آن‌ها استفاده نمی‌کنند. باید زنجیرهٔ وابستگی‌های Theme، ImageReceiver، مدل‌های پیام و کنترلرهای داخلی UI منتقل و فقط عملیات backend از طریق bridge به هم‌صدا هدایت شود. تا آن زمان Compose و اجزای موقت حذف نخواهند شد.

## هدف نهایی

هدف این مهاجرت ساخت یک رابط کاربری «تلگرام‌مانند با Compose» نیست. هدف، استفاده مستقیم و حداکثری از سورس رسمی رابط کاربری Telegram Android در هم‌صدا است؛ به‌طوری‌که کد رسم، ساختار Viewها، رفتارهای لمسی، فهرست‌ها، حباب‌ها، نوار نوشتن، منوها، تم و انیمیشن‌ها از پیاده‌سازی اصلی Telegram بیایند، نه اینکه دوباره در Compose یا Viewهای دست‌ساز HamSeda بازنویسی شوند.

موتورهای اختصاصی HamSeda باید پشت یک مرز اتصال باقی بمانند:
- Wi‑Fi Direct و Bluetooth
- کشف و جفت‌سازی دستگاه‌ها
- رمزنگاری و نشست امن
- پیام‌رسانی آفلاین و Room
- انتقال فایل محلی
- سرویس صوتی PTT

هیچ‌یک از شبکه، حساب کاربری یا پروتکل MTProto تلگرام نباید جایگزین این بخش‌ها شود.

## یافته‌های معماری از سورس رسمی

نسخه مبنا: `TelegramMessenger/Telegram-Android`، commit
`4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`.

- UI رسمی عمدتاً Java است و از Android View، Canvas، Drawable، RecyclerView و کامپوننت‌های سفارشی خود تلگرام استفاده می‌کند.
- در این پیاده‌سازی موتور گرافیکی مجزایی مانند Unity یا Skia wrapper اختصاصی برای کل برنامه وجود ندارد؛ رندر رابط کاربری بر پایه Android Framework و کلاس‌های سفارشی Telegram است.
- `org.telegram.ui` حدود ۲۵۰ ورودی سطح اول دارد؛ `org.telegram.ui.Components` بیش از ۵۰۰ ورودی دارد.
- صفحات اصلی مانند `DialogsActivity` و `ChatActivity` مستقل نیستند: به `AndroidUtilities`، `Theme`، `MessagesController`، `MessagesStorage`، `ImageReceiver`، `TLRPC`، `NotificationCenter` و کلاس‌های متعدد دیگر وابسته‌اند.
- بنابراین کپی چند فایل نمایشی یا فقط پوشه `ui` کافی نیست. باید زنجیره وابستگی لازم برای UI واقعی را هم وارد کنیم و نقاطی را که داده یا عملیات پیام‌رسانی Telegram را فراخوانی می‌کنند به آداپتورهای HamSeda متصل کنیم.

## معماری مقصد

1. **UI runtime:** Java + Android View، مطابق معماری رسمی Telegram.
2. **Rendering:** استفاده مستقیم از Drawableها، Canvas rendererها، سلول‌ها، فهرست‌ها و کامپوننت‌های Telegram؛ بدون بازسازی ظاهری آن‌ها با Compose.
3. **Navigation:** استفاده از ساختار صفحه/Fragment/ActionBar تلگرام، با نگاشت مقصدهای هم‌صدا.
4. **Data boundary:** تعریف آداپتورهای HamSeda برای conversation، peer، message، unread، typing، attachment، delivery و profile.
5. **Operations boundary:** رویدادهای Send، Reply، Edit/Delete در صورت پشتیبانی هم‌صدا، Read، Attach و انتقال فایل باید به سرویس‌های خود HamSeda برسند.
6. **Preserved backend:** لایه‌های transport، crypto، database و PTT از UI جدا می‌مانند و نباید وابستگی به Telegram networking پیدا کنند.

Compose فقط تا زمان انتقال کامل صفحات می‌تواند به‌عنوان لایه انتقالی باقی بماند. بعد از مهاجرت آخرین صفحه، Compose UI، Material3 و bridgeهای موقت حذف می‌شوند. کد Kotlin مربوط به موتورهای فعلی هم‌صدا لازم نیست صرفاً برای تغییر ظاهر به Java تبدیل شود؛ زبان UI به Java تغییر می‌کند و Kotlin می‌تواند در منطق موجود backend باقی بماند.

## مراحل اجرایی

| مرحله | محدوده | معیار پذیرش |
|---|---|---|
| 0 | تثبیت revision، بررسی مجوزها، فهرست وابستگی‌ها و مرز backend | هیچ کد UI بدون منبع/نسخه/مجوز ثبت نشود |
| 1 | انتقال زیرساخت UI تلگرام: AndroidUtilities موردنیاز، Theme، ActionBar، BaseFragment، Navigation، RecyclerListView، image/render helpers | یک shell واقعی Telegram-based بالا بیاید؛ نه View دست‌ساز جایگزین |
| 2 | انتقال واقعی فهرست گفتگوها و جست‌وجو | سلول‌ها، منوها، انتخاب چندگانه، انیمیشن‌ها و اسکرول از سورس تلگرام |
| 3 | انتقال صفحه چت و renderer پیام | ChatMessageCell، grouped messages، reply/forward/service messages و bubble rendering از سورس تلگرام |
| 4 | انتقال composer و attach sheet | ChatActivityEnterView و پیوست‌ها از سورس تلگرام؛ عملیات به HamSeda bridge |
| 5 | انتقال پروفایل، تنظیمات، صفحات فایل و منوهای context | صفحات UI از ساختار اصلی Telegram با داده‌های هم‌صدا |
| 6 | تم، آیکون، فونت، RTL و رفتار سیستم | تطبیق بصری/تعامل با نسخه پین‌شده Telegram و حفظ ترجمه فارسی |
| 7 | حذف کامل Compose UI و اجزای موقت | هیچ صفحه اصلی UI با Compose/Material3 باقی نماند |
| 8 | تست یکپارچه و بهینه‌سازی | CI سبز، تست API 26 تا 37، ناوبری سه‌دکمه‌ای Samsung، IME، RTL، حافظه و اسکرول |

## فایل‌های مرجع اصلی در upstream

- `TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java`
- `TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBar.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java`
- `TMessagesProj/src/main/java/org/telegram/ui/Components/RecyclerListView.java`
- `TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java`

این فایل‌ها نقشه شروع هستند؛ انتقال باید با dependency graph واقعی و کامپایل مرحله‌ای پیش برود، نه کپی کورکورانه پوشه‌ها.

## مجوز و انتساب

صفحه رسمی Telegram، برنامه Android را تحت GNU GPL v2 or later معرفی می‌کند:
https://telegram.org/apps

برای فایل‌های اقتباسی باید copyright، header و پیوند به فایل upstream و commit ثابت بماند. `THIRD_PARTY_NOTICES.md` باید برای هر دسته از سورس‌های منتقل‌شده به‌روزرسانی شود. مجوز هر dependency و asset جداگانه بررسی می‌شود؛ تغییر فایل LICENSE به‌تنهایی جایگزین این بررسی نیست.

تلگرام صراحتاً می‌خواهد برنامه‌های مشتق‌شده نام/لوگوی رسمی تلگرام را به‌عنوان هویت برنامه استفاده نکنند و روشن باشد که برنامه رسمی نیست:
https://github.com/TelegramMessenger/Telegram-Android

## وضعیت فعلی

این شاخه هنوز مرحله انتقال کامل نیست. اجزای بومی دست‌ساز موجود صرفاً گام موقت بوده‌اند و معیار نهایی محسوب نمی‌شوند. هدف بعدی جایگزینی آن‌ها با پیاده‌سازی‌های upstream و آداپتورهای داده/عملیات HamSeda است. این PR تا زمانی که build، تست‌های دستگاه و تطبیق رابط تکمیل نشده‌اند نباید merge شود.


## گام افزایشی اخیر: نشانگر تایپ اصلی تلگرام

در commit بعد از انتقال `BackDrawable`، منطق انیمیشن سه‌نقطه‌ای `TypingDotsDrawable` از revision ثابت تلگرام وارد شده است:
- الگوی سه نقطه، تأخیر پله‌ای ۱۵۰ میلی‌ثانیه و منحنی کاهش سرعت اصلی حفظ شده‌اند.
- وابستگی‌های `UserConfig`، `NotificationCenter` و `Theme` حذف شده‌اند؛ انیمیشن از callback استاندارد خود `Drawable` با نرخ محدود حدود ۳۰ فریم بر ثانیه استفاده می‌کند.
- نشانگر فقط هنگام تایپ مخاطب و اتصال View فعال است؛ با پایان تایپ یا جداشدن View از صفحه، زمان‌بندی متوقف و وضعیت بازنشانی می‌شود.
- سربرگ چت، عبارت وضعیت را از مدل هم‌صدا می‌گیرد و صرفاً رسم نقاط متحرک را از کد اقتباسی تلگرام انجام می‌دهد.

این گام هنوز انتقال کامل `ActionBar` یا `ChatActivity` نیست؛ پوستهٔ میزبان فعلی موقت باقی مانده است.


## گام افزایشی اخیر: MenuDrawable اصلی تلگرام

کلاس `org.telegram.ui.ActionBar.MenuDrawable` از همان revision پین‌شده وارد و در نوار بالایی فهرست گفتگوها فعال شد:
- شکل سه‌خطی، تبدیل همبرگری به فلش، زمان‌بندی و interpolation از سورس تلگرام حفظ شده است.
- وابستگی‌های Theme و MediaActionDrawable و دسترسی مستقیم به AndroidUtilities از Drawable حذف و به shim محدود هم‌صدا هدایت شده‌اند.
- رنگ آیکون و پس‌زمینه از تم واقعی هم‌صدا تزریق می‌شوند.
- لمس دکمه، منوی «یافتن هم‌صحبت» و «تنظیمات» را باز می‌کند؛ با بسته‌شدن منو، انیمیشن به حالت همبرگری بازمی‌گردد.
- صفحهٔ چت همچنان از BackDrawable اصلی استفاده می‌کند و نشانگر تایپ مستقل در کنار وضعیت باقی می‌ماند.

این انتقال، خود کلاس Drawable اصلی تلگرام است، نه یک آیکون بازطراحی‌شده؛ بااین‌حال هنوز کل کلاس `ActionBar` و `ActionBarLayout` یا runtime صفحات Telegram منتقل نشده‌اند.

## ممیزی انتقال ActionBar و ActionBarLayout (۱۷ دسامبر ۲۰۲۶)

پیش از کپی/فعال‌سازی این دو کلاس، زنجیره وابستگی دقیق revision پین‌شده بررسی و blobهای upstream قفل شدند. نتیجه شامل وابستگی مستقیم ActionBar، ActionBarLayout، BaseFragment، منوها و مرزهای backend در سند زیر است:

- [ممیزی زنجیره runtime و برنامه انتقال مرحله‌ای](TELEGRAM_ACTIONBAR_RUNTIME_AUDIT.md)

این ممیزی به معنی انتقال یا فعال‌شدن ActionBar اصلی نیست. میزبان فعلی هنوز انتقالی است. انتقال اجرایی فقط زمانی قابل اعلام است که زنجیره لازم بدون واردکردن Telegram account/MTProto/storage به هم‌صدا منتقل و داخل برنامه فعال شده باشد.

## مرحلهٔ متن ActionBar (۱۷ دسامبر ۲۰۲۶)

شاخهٔ ادامهٔ مهاجرت، `SimpleTextView` اقتباسی و helperهای `StaticLayoutEx` و `EmptyStubSpan` را اضافه می‌کند. هستهٔ متن/اندازه‌گیری/RTL/ellipsize/اسکرول حفظ شده و runtime مربوط به custom emoji و spoiler intentionally حذف شده است؛ این قابلیت‌ها برای action-bar title ضروری نیستند و با backend تلگرام گره می‌خورند.

جزئیات و مرزهای این اقتباس در `docs/TELEGRAM_ACTIONBAR_RUNTIME_AUDIT.md` ثبت شده‌اند. این زیرمرحله هنوز منوها یا ActionBar اصلی را فعال نمی‌کند.


## مرحلهٔ منو و popup نوار بالا (۱۷ دسامبر ۲۰۲۶)

زیرساخت منوی نوار بالا به شاخهٔ بعدی انتقال داده شد:
- `ActionBarMenu`: مدیریت منوی افقی، شناسهٔ آیتم‌ها، اضافه‌کردن تنبل و callbackهای میزبان.
- `ActionBarMenuItem`: آیکون/عنوان، زیرمنو و فیلد جست‌وجوی native با کنترل IME.
- `ActionBarPopupWindow`: پنجرهٔ popup، container اسکرول‌پذیر و transition سبک.
- Theme و palette: رنگ پس‌زمینه، متن، آیکون و selector زیرمنو در تم روشن/تیره.

این کد، نسخهٔ کامل upstream نیست؛ بخش‌هایی که به اکانت، مدل پیام، فیلترهای تلگرام، RLottie، emoji، reactions، image cache و blur وابسته‌اند عمداً در آداپتور هم‌صدا وارد نشده‌اند. رویدادهای منو از طریق `ActionBarMenu.Host` به صفحهٔ میزبان تحویل داده می‌شوند.

این مرحله هنوز ActionBar اصلی تلگرام را به MainActivity متصل نمی‌کند. مرحلهٔ بعدی، اقتباس/انتقال `ActionBar.java` و اتصال آن به `SimpleTextView`، `ActionBarMenu` و Theme هم‌صدا است؛ پس از آن سراغ BaseFragment و navigation stack می‌رویم.


## مرحلهٔ هستهٔ ActionBar (۱۷ دسامبر ۲۰۲۶)

کلاس `ActionBar.java` به‌صورت اقتباس UI-only اضافه شد و اکنون اجزای زیر را به هم متصل می‌کند:
- `SimpleTextView` برای title و subtitle.
- `BackDrawable` برای back button.
- `ActionBarMenu` برای منوی افقی، آیتم‌ها و جست‌وجو.
- `Theme` برای رنگ‌های light/dark و به‌روزرسانی ظاهر.
- Android WindowInsets برای اشغال اختیاری فضای status bar.

این کلاس از Fragment stack، account/message models، blur/glass، avatar/media runtime و Telegram network/storage استفاده نمی‌کند. فایل upstream کامل ۲۷۷۸ خط است؛ این پیاده‌سازی بخش هستهٔ قابل‌استفاده در هم‌صدا را اقتباس می‌کند و کپی کامل آن نیست.

**نکتهٔ اتصال:** در این مرحله کلاس ActionBar مستقل و آمادهٔ میزبانی است؛ `TelegramActionBarView` فعلی در Compose هنوز به‌عنوان host صفحه‌ها باقی مانده تا مهاجرت بعدی بتواند avatar، typing indicator و callbacks مختص HamSeda را بدون regression به ActionBar جدید منتقل کند.
