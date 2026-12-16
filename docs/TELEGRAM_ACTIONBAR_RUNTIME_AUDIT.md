# ممیزی زنجیره وابستگی ActionBar و ActionBarLayout تلگرام

## دامنه و نتیجه

این ممیزی روی همان revision ثابت ثبت‌شده در `vendor/Telegram-Android` انجام شده است:

- Repository: `TelegramMessenger/Telegram-Android`
- Commit: `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- هدف ممیزی: انتقال واقعی `ActionBar` و سپس `ActionBarLayout` بدون واردکردن حساب، MTProto، دیتابیس یا شبکه تلگرام به هم‌صدا.

**نتیجه:** انتقال مستقیم دو فایل به `app/src/main/java` در وضعیت فعلی ایمن یا قابل‌کامپایل نیست. این دو کلاس به لایه‌های زیادی از Runtime تلگرام وابسته‌اند. بنابراین این شاخه زنجیره وابستگی و شناسه دقیق سورس را قفل می‌کند؛ انتقال اجرایی باید به‌صورت زیرمرحله‌های کامپایل‌پذیر و با جایگزینی وابستگی‌های backend انجام شود. این سند ادعای فعال‌شدن ActionBar یا ActionBarLayout را ندارد.

## اندازه و شناسه سورس upstream

| کلاس | خطوط | اندازه بایت | Git blob |
|---|---:|---:|---|
| `ActionBar.java` | 2,778 | 115,412 | `b787c2fafceb858a77c91ef7cbb51be3a2577ba0` |
| `ActionBarLayout.java` | 3,743 | 169,186 | `6295e1060b3c232fa5535318618fd4fa391438af` |
| `BaseFragment.java` | 1,771 | 61,442 | `b152aac3307395516a8ce977216c5f08aaca2f0d` |
| `ActionBarMenu.java` | 720 | 26,508 | `49c4c96c20a07e773f332aa158ada3c0807372fc` |
| `ActionBarMenuItem.java` | 2,918 | 124,469 | `173d8c0bb8ee43883f54bdfbde866bdfff02c198` |
| `INavigationLayout.java` | 468 | 16,275 | `308858460b37a4543979c6ce370d30722baac0d5` |

فقط `ActionBar.java` و `ActionBarLayout.java` روی‌هم بیش از 5,500 خط کد دارند. علاوه بر importهای Android/AndroidX، به‌ترتیب 28 و 30 import از بسته‌های Telegram و animatorهای جانبی دارند. `BaseFragment` نیز 36 import از همین خانواده‌ها دارد.

## گراف وابستگی مشاهده‌شده

### ActionBar

```
ActionBar
 ├─ Android Framework / AndroidX RecyclerView
 ├─ Theme + ResourcesProvider + Colorable
 ├─ AndroidUtilities + LocaleController + NotificationCenter
 ├─ ActionBarMenu
 │   └─ ActionBarMenuItem
 │       ├─ ActionBarPopupWindow
 │       ├─ Search / FiltersView
 │       ├─ RLottie / emoji / image / blur helpers
 │       └─ Telegram animation helpers
 ├─ LayoutHelper + SimpleTextView + SectionsScrollView
 ├─ ChatAvatarContainer / BackupImageView
 ├─ AnimatedEmojiDrawable / FireworksEffect / SnowflakesEffect
 └─ Blur / Glass / MainTabs integrations
```

این فهرست صرفاً مجموعه importها نیست؛ بعضی از انواعِ بدون import نیز از کلاس‌های هم‌پکیج ActionBar استفاده می‌کنند. به همین دلیل اضافه‌کردن فقط `ActionBar.java` کافی نیست.

### ActionBarLayout

```
ActionBarLayout
 ├─ INavigationLayout
 ├─ BaseFragment stack
 │   └─ ActionBar + Theme + fragment lifecycle
 ├─ AndroidUtilities / Utilities / LayoutHelper
 ├─ AnimationNotificationsLocker / SharedConfig / BuildVars / FileLog
 ├─ ImageLoader / MessagesController
 ├─ LaunchActivity / ChatActivity / MainTabsActivity
 ├─ ChatAttachAlert / AttachSheetDialog / Bulletin / GroupCallPip
 ├─ StoryViewer / BotWebViewSheet / EmptyBaseFragment
 └─ FloatingDebug + view/inset/transition helpers
```

### وابستگی ممنوع برای انتقال به هم‌صدا

`BaseFragment` و برخی مسیرهای `ActionBarLayout` مستقیماً به اجزایی از حساب و پیام‌رسانی تلگرام متصل‌اند؛ از جمله `AccountInstance`، `MessagesController`، `MessagesStorage`، `SendMessagesHelper`، `UserConfig`، `ConnectionsManager` و `TLRPC`.

این اجزا نباید برای راه‌اندازی UI وارد هم‌صدا شوند. داده و عملیات باید از مرز `TelegramUiDataSource` و قراردادهای navigation هم‌صدا عبور کنند. هر فراخوانی مربوط به account/network/storage باید حذف یا به adapter هم‌صدا تبدیل شود؛ stub خامی که صرفاً بیلد را سبز کند، قابل‌قبول نیست.

## ترتیب اجرایی پیشنهادی برای ادامه

1. **بستن قراردادهای پایه:** theme/color provider، density/animation utility، string/resource provider، image placeholder/receiver و navigation delegate؛ بدون هیچ وابستگی به Telegram account یا MTProto.
2. **انتقال ActionBar:** انتقال زنجیرهٔ لازم از `ActionBar`، `ActionBarMenu`، `ActionBarMenuItem` و popupها؛ قابلیت‌های اختصاصی تلگرام که در هم‌صدا backend ندارند باید پشت interface خاموش/جدا شوند، نه اینکه controller تلگرام وارد شود. هر زیرمرحله باید به‌تنهایی compile شود.
3. **انتقال BaseFragment محدودشده:** lifecycle و view ownership لازم برای UI، با پیاده‌سازی host هم‌صدا؛ نه انتقال کامل controllerهای حساب تلگرام.
4. **انتقال ActionBarLayout:** اضافه‌کردن navigation stack و transitionها پس از آماده‌شدن BaseFragment و ActionBar. مقصدها باید با delegate هم‌صدا مدیریت شوند و back/gesture/insets روی Android 8 تا 17 تست شوند.
5. **فعال‌سازی در MainActivity:** فقط پس از داشتن حداقل یک صفحهٔ واقعی Telegram-based و تست بازگشت، چرخش، RTL، IME و نوار ناوبری سه‌دکمه‌ای.

## مرز فعلی برنامه

- `BackDrawable` و `MenuDrawable` از revision پین‌شده در کد فعال استفاده می‌شوند.
- `TelegramActionBarView` هنوز میزبان انتقالی دست‌ساز است؛ جایگزین `ActionBar` اصلی تلگرام نیست.
- `ActionBarLayout` و stack صفحات Telegram هنوز در چرخه اجرایی برنامه فعال نیستند.
- `Compose` تا مهاجرت صفحه‌ها باید باقی بماند؛ حذف زودهنگام آن برنامه را از مسیرهای فعال فعلی محروم می‌کند.

## اعتبارسنجی

اسکریپت `.github/scripts/verify-telegram-actionbar-source-lock.sh` commit و Git blob فایل‌های پایه را با شناسه‌های بالا مقایسه می‌کند. این قفل مانع از آن می‌شود که انتقال مرحله‌ای ناخواسته روی revision متفاوت انجام شود.

**معیار خروج این ممیزی:** سورس و وابستگی‌های واقعی شناسایی و قفل شده‌اند. معیار خروج مرحله انتقال هنوز build موفق، تست‌های واحد/یکپارچگی و فعال‌شدن واقعی در برنامه است؛ این ممیزی به‌تنهایی آن معیار را برآورده نمی‌کند.

## زیرمرحلهٔ پایه‌سازی runtime رابط کاربری (۱۷ دسامبر ۲۰۲۶)

دو وابستگی واقعی از سورس رسمی به‌صورت byte-for-byte وارد سورس کامپایل‌شوندهٔ برنامه شده‌اند:

- `org.telegram.ui.Components.LayoutHelper`: ساخت LayoutParams، تبدیل dp، و محاسبهٔ gravity نسبی/RTL.
- `org.telegram.ui.Components.CubicBezierInterpolator`: حل‌کنندهٔ اصلی منحنی بیزیر و presetهای انیمیشن تلگرام.

برای اجرای این فایل‌ها، facadeهای محدود `org.telegram.messenger.AndroidUtilities` و `LocaleController` اضافه شده‌اند. این facadeها فقط density و جهت زبان را ارائه می‌کنند و هیچ حساب، کنترلر پیام، شبکه، اعلان یا ذخیره‌سازی تلگرام را راه‌اندازی نمی‌کنند. initialization آن‌ها از `MainActivity` انجام می‌شود.

CI علاوه بر قفل قبلی، hash هر فایل کپی‌شده را با Git blob سورس پین‌شده مقایسه می‌کند؛ بنابراین تغییر ناخواسته یا drift در نسخهٔ کپی‌شده تشخیص داده می‌شود.

این گام، انتقال زیرساخت layout و interpolation است؛ هنوز به‌معنی انتقال کلاس اصلی `ActionBar` یا `ActionBarLayout` و جایگزینی toolbar میزبان فعلی نیست. مرحلهٔ بعدی بر همین primitives، قراردادهای Theme/ResourcesProvider و menu/view dependencies را آماده می‌کند تا بتوان خود ActionBar را بدون وابستگی به runtime حساب تلگرام منتقل کرد.

## زیرمرحلهٔ Theme / ResourcesProvider

برای آماده‌کردن کلاس اصلی ActionBar، یک facade سازگار با زیرمجموعهٔ Theme موردنیاز UI اضافه شد:

- `Theme.ResourcesProvider` و `Theme.Colorable` با قرارداد کمینهٔ لازم برای صفحه‌های native.
- نگاشت color keyهای ActionBar به palette روشن/تیرهٔ هم‌صدا.
- ساخت selector/ripple drawable و helperهای alpha/filling paint.
- مقداردهی حالت تیره از `MainActivity` و مصرف مستقیم color keyها توسط میزبان native فعلی `TelegramActionBarView`.

این فایل **کپی سورس Theme تلگرام نیست**؛ یک adapter متعلق به هم‌صداست. سیستم theme files، wallpaper، holiday effects، accounts و کنترلرهای تلگرام عمداً در آن وجود ندارند. این مرز اجازه می‌دهد ActionBar به رنگ‌های هم‌صدا متصل شود، بدون آنکه runtime تم یا حساب تلگرام حمل شود.

### تکمیل facade ابزارهای AndroidUtilities

برای کاهش تعداد نقاطی که هنگام انتقال ActionBar نیاز به بازنویسی دارند، facade محدود `org.telegram.messenger.AndroidUtilities` اکنون علاوه بر dp و density این موارد را نیز پوشش می‌دهد:

- وضعیت ابعاد صفحه، ارتفاع status bar، touch slop و تشخیص tablet بر اساس `smallestScreenWidthDp`.
- interpolation عددی، cascade animation، و Typeface نیمه‌ضخیم.
- اجرای callback روی main thread و لغو callback، برای lifecycle منوها و popupها.
- نمایش/مخفی‌کردن IME و تغییر appearance آیکون‌های status bar.
- جایگزینی drawable متحرک ImageView با انیمیشن سبک.

تابع تبدیل فلش به ImageSpan فعلاً متن اصلی را بدون تغییر برمی‌گرداند، چون asset تلگرام هنوز منتقل نشده است. تمام این APIها صرفاً UI هستند و به ApplicationLoader یا backend تلگرام متصل نیستند.

## انتقال زیرساخت متن تلگرام

سه جزء از زنجیرهٔ متن وارد سورس کامپایل‌شونده شدند:

- `org.telegram.ui.ActionBar.SimpleTextView`: نسخهٔ اقتباسی از سورس رسمی تلگرام با حفظ محاسبه و ترسیم متن، alignment/RTL، ellipsize، اسکرول متن‌های بلند، Drawableهای جانبی و دریافت کلیک.
- `org.telegram.ui.Components.StaticLayoutEx`: سازندهٔ layout چندخطی با حذف فقط branch مربوط به AnimatedEmojiSpan و جایگزینی FileLog با Android Log.
- `org.telegram.ui.Components.EmptyStubSpan`: فایل upstream بدون تغییر.

در نسخهٔ هم‌صدا، custom animated emoji و spoiler effect از این کلاس حذف شده‌اند؛ چون ActionBar برای عنوان و زیرعنوان به آن‌ها نیاز ندارد و فعال‌سازی آن‌ها زنجیرهٔ سنگین media/account را می‌کشاند. به‌جای وابستگی به `DialogCell.FixedWidthSpan` یک ReplacementSpan محلی برای حفظ فضای Drawable جایگزین شده است.

CI وجود قابلیت‌های اصلی text view و نبود import/reference اجرایی به Emoji, Spoiler, DialogCell و backend پیام‌رسان را کنترل می‌کند. این مرحله هنوز انتقال ActionBarMenu/Popup یا خود ActionBar نیست؛ اما وابستگی اصلی نمایش عنوان و زیرعنوان را فراهم می‌کند.


## انتقال لایهٔ منو و popup مربوط به ActionBar (۱۷ دسامبر ۲۰۲۶)

در شاخهٔ `feature/telegram-actionbar-popup-menu-rebased-20261217` سه کلاس UI در زیرمسیر `org.telegram.ui.ActionBar` اضافه شده‌اند:

- `ActionBarMenu`: ظرف افقی منو، مدیریت IDها، درج آیتم، lazy item، callback کلیک، اندازه‌گیری عرض و هماهنگی وضعیت جست‌وجو.
- `ActionBarMenuItem`: نمایش آیکون/متن، آیتم‌های زیرمنو، selector، فیلد جست‌وجو و کنترل IME.
- `ActionBarPopupWindow`: پنجرهٔ popup بومی اندروید، container اسکرول‌پذیر آیتم‌ها، اندازه‌گیری عرض هماهنگ آیتم‌ها و انیمیشن سبک ورود/خروج.

این مرحله **انتقال کامل byte-for-byte فایل‌های upstream نیست**؛ دو کلاس Menu و MenuItem به‌دلیل حجم زیاد و وابستگی‌های model/media به‌صورت اقتباس سازگار با APIهای اصلی پیاده‌سازی شده‌اند. Popup نیز از قراردادهای اصلی استفاده می‌کند ولی rendering اختصاصی واکنش‌ها، swipe-back و سرویس‌های Blur را حمل نمی‌کند.

### مرزهای عمدی

موارد زیر از dependency closure حذف شده‌اند و در مرحلهٔ منو وارد HamSeda نمی‌شوند:
- `UserConfig`, `TLRPC`, `ChatObject` و مدل/حساب تلگرام.
- `FiltersView` و فیلترهای اختصاصی رسانه/گفتگو.
- `RLottieDrawable`, emoji/reactions، image cache و blur providers.
- `AnimationNotificationsLocker`, `FileLog` و `PopupSwipeBackLayout`.

به‌جای parent مستقیم `ActionBar`، قرارداد `ActionBarMenu.Host` قرار گرفته است؛ مرحلهٔ بعدی می‌تواند `ActionBar.java` را به آن متصل کند. منو عملیات واقعی را اجرا نمی‌کند: فقط ID رویداد را به میزبان می‌سپارد تا host هم‌صدا آن را به navigation و state خودش متصل کند.

Palette هم‌صدا اکنون color keyهای زیرمنو را برای حالت روشن/تیره ارائه می‌دهد. انیمیشن popup با Android Property Animator پیاده شده و در این مرحله تنها از Viewهای native استفاده می‌کند.

**محدودهٔ خروج:** منو و popup قابل‌کامپایل مستقل در نظر گرفته شده‌اند؛ این مرحله هنوز `ActionBar.java`، `ActionBarLayout` یا Fragment stack را منتقل یا فعال نمی‌کند. معیار پذیرش نهایی، اجرای CI و تست تعاملی روی APIهای پشتیبانی‌شده است.


## انتقال هستهٔ ActionBar (۱۷ دسامبر ۲۰۲۶)

کلاس `org.telegram.ui.ActionBar.ActionBar` در شاخهٔ `feature/telegram-actionbar-core-20261217` اضافه شد. این کلاس هستهٔ نوار بالا را به اجزای مراحل قبلی متصل می‌کند:

- عنوان و زیرعنوان با `SimpleTextView` منتقل‌شده.
- دکمهٔ بازگشت با `BackDrawable`.
- ساخت و میزبانی `ActionBarMenu` و تحویل رویدادهای آیتم به callback میزبان.
- هماهنگی وضعیت باز/بسته‌شدن search field با عنوان و زیرعنوان.
- رنگ‌بندی از Theme facade و به‌روزرسانی رنگ منو/آیکون‌ها.
- دریافت inset نوار وضعیت از Android WindowInsets و اندازه‌گیری/چیدمان native.

### موارد خارج از محدوده
فایل upstream کامل ۲۷۷۸ خط دارد؛ کپی کامل آن وابستگی‌های متعددی به BaseFragment، navigation layout، حساب و پیام، blur/glass، آواتار گفتگو، media filters، holiday effects، animated emoji و سرویس‌های انیمیشن وارد می‌کرد. این موارد عمداً حذف شده‌اند. نسخهٔ هم‌صدا اقتباس سازگار از قراردادهای اصلی است، نه پورت byte-for-byte.

این مرحله هنوز جایگزینی مستقیم `TelegramActionBarView` در تمام صفحات Compose نیست؛ ابتدا هستهٔ مستقل ActionBar و اتصال درونی آن به text/menu/theme primitives آماده شده است. مرحلهٔ بعدی، مهاجرت host فعلی صفحه‌ها به این هسته با حفظ avatar/typing/search و بررسی insetها در Android 8 تا نسخه‌های جدید است.
