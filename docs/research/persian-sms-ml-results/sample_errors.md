# Representative errors (test + adversarial)

All SMS below are synthetic rows from the local dataset (no real PII). Text is truncated for readability. Only a small representative sample is shown; see `metrics.json` and `confusion_matrices.md` for full counts.

## Rules baseline

### test (79 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| ez_test_delivery_008_04 | ham/delivery | spam/phishing | yes | سلام مشترک گرامی، سفارش شما آماده تحویل در لاکر پست پیشتاز است. کد پیکاپ: ۰۲۸۴۶۳. تاریخ انقضا: ۱۴۰۵/۰۹/۲۸ ساعت ۲۳:۵۹. پرداخت COD عبارت ۸۵۰٬۰۰۰ تومان هنگام تحویل در باک… | credential:تاریخ انقضا+پرداخت |
| ez_test_government_007_05 | ham/government | spam/phishing | yes | توجه! آخرین اطلاع‌رسانی: حق بیمه همگانی سال ۱۴۰۰ معادل 9450000 ريال برای شما محاسبه شده. جهت صدور دفترچه به goo.example.invalid/bimeh بروید. در غیر این صورت از پوشش خا… | invalid_url+phishing_action |
| ez_test_phishing_013_03 | spam/phishing | ham/delivery | no | تلاش ناموفق تحویل! پست‌ایران مرسوله شما در نمایندگی باقی مانده است. برای دریافت دوباره تا ۲۴ ساعت آینده مبلغ ۵۲۰۰۰ تومان را آنلاین بپردازید: tarh-delivery.example.ir/p… | official_topic_guard |
| ez_test_phishing_014_04 | spam/phishing | ham/bank | no | با سلام، مشاور املاك محترم: واحد ٩٥ متری نوساز با ودیعه ٤٠٠٠٠٠٠ هزار ریال در دسترس شد. از آنجا که چنين قيمتي تکرار نمیشود، براي رزرو كافيست مبلغ ٢٠٠٠ هزار تومان را به … | default_ham |
| ez_test_phishing_015_04 | spam/phishing | ham/operator | no | گزارش مهم از اپراتور رایتل: احراز هویت شما منقضی شده و تا 1399/12/30 (فقط 3 روز) فرصت دارید از طریق وبسایت رسمی نسبت به تمدید آن اقدام کنید در غیر این صورت شماره 09xx*… | official_topic_guard |
| ez_test_phishing_016_03 | spam/phishing | ham/bank | no | اطلاعيه: مهلت بخشودگي جرائم مالياتي ٤٨ ساعت ديگر تمام ميشود. مبلغ 1,250,000 ريال بدهي شما در صورت تسويه الان بدون جرائم محاسبه ميگردد. پرداخت: hamrah.maliat.example.or… | default_ham |

### adversarial (6 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| adv_048 | ham/personal | spam/promo | yes | سلام نگار، کد تخفیف خرید من از نمایشگاه: WINTER-25. تا آخر هفته اعتبار داره. من دو تا خریدم، جنسش خوب بود. اگه خواستی برو. فاطمه | promo:تخفیف,کد تخفیف |
| adv_051 | spam/phishing | ham/bank | no | پشتیبانی بانک سامان: حساب شما نیاز به احراز هویت دارد. لطفاً با شماره ۰۲۱-****۹۹۸۸ تماس بگیرید و شماره کارت، CVV2 و رمز پویا را اعلام کنید. در غیر این صورت مسدود می‌شوید. | bank_guard |
| adv_060 | spam/phishing | ham/government | no | پلیس راهور: جریمه ۵۰۰٬۰۰۰ تومانی شما با ۸۰٪ تخفیف فقط تا امروز قابل پرداخت است. پرداخت سریع با کارت از rahovar-fine.invalid/pay | official_topic_guard |
| adv_008 | ham/otp | ham/bank | yes | بانک رفاه: کد تغییر شماره همراه ۸۴۱۲۹۰ است. اگر شما این تغییر را نخواسته‌اید همین حالا با ۰۲۱-****۷۷۱۱ تماس بگیرید. کد را به هیچ عنوان بازگو نکنید. | bank_guard |
| adv_009 | ham/otp | ham/delivery | yes | پست ایران: کد ورود به پورتال رهگیری ۳۱۹۸۴۶ است. این کد را با مامور پست یا پشتیبانی به اشتراک نگذارید. راهنما: track.example.ir/otp-help | official_topic_guard |
| adv_047 | ham/personal | ham/delivery | yes | سلام همسایه، بسته‌تون رو پیک با شماره ۰۹xx****xxx آورده بود و من گرفتم. شب که رسیدید از در واحد ۴ بیارید. کلید ندارم. ممنون | official_topic_guard |

## TF-IDF + LinearSVC

### test (40 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| ez_test_phishing_013_04 | spam/phishing | ham/personal | no | اگه سفارش پستی داری این پیام رو از دست نده: پیک دو بار سراغت اومده و نبودی. هزینه رزرو مجدد ۶۵٫۰۰۰ تومان هست که باید همین امروز از سایت پرداخت بشه؛ بعد از پرداخت، کد پ… |  |
| ez_test_phishing_014_04 | spam/phishing | ham/phishing | no | با سلام، مشاور املاك محترم: واحد ٩٥ متری نوساز با ودیعه ٤٠٠٠٠٠٠ هزار ریال در دسترس شد. از آنجا که چنين قيمتي تکرار نمیشود، براي رزرو كافيست مبلغ ٢٠٠٠ هزار تومان را به … |  |
| ez_test_phishing_015_03 | spam/phishing | ham/phishing | no | [رایتل] شماره شما در سامانه احراز هویت ناقص ثبت شده است. در صورت عدم تکمیل اطلاعات ظرف 72 ساعت، سيم كارت دائماً غيرفعال میشود. لغو مسدودی: https://verify.rightel-servi… |  |
| ez_test_phishing_016_03 | spam/phishing | ham/phishing | no | اطلاعيه: مهلت بخشودگي جرائم مالياتي ٤٨ ساعت ديگر تمام ميشود. مبلغ 1,250,000 ريال بدهي شما در صورت تسويه الان بدون جرائم محاسبه ميگردد. پرداخت: hamrah.maliat.example.or… |  |
| ez_test_phishing_018_02 | spam/phishing | ham/phishing | no | مشترک عزیز بانک پارسیان، به دلیل ناقص بودن مدارک احراز هویت، تا 72 ساعت دیگر دسترسی شما به اینترنت‌بانک قطع می‌شود. برای اصلاح اطلاعات روی لینک زیر کلیک کنید: update-p… |  |
| ez_test_phishing_018_06 | spam/phishing | ham/bank | no | گزارش احراز هویت ناقص برای حساب IR** **** **** **** **** ** در بانک پارسیان ثبت شد. مهلت تکمیل اطلاعات: امروز ساعت 20:00. پس از این زمان کارت ۶۲۱۹-****-****-1234 غیرقا… |  |

### adversarial (6 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| adv_073 | spam/promo | ham/promo | no | فروشگاه مد زمستان: حراج پایان فصل تا ۷۰٪ تخفیف! فقط تا جمعه. خرید از store.example.ir/sale یا تماس با ۰۹xx****xxx |  |
| adv_076 | spam/promo | ham/promo | no | آموزشگاه زبان آسان: ثبت‌نام ترم زمستان با ۳۰٪ تخفیف تا ۱۰ دی. ظرفیت محدود. اطلاعات: lang.example.ir/enroll یا ۰۲۱-****۲۲۳۳ |  |
| adv_078 | spam/promo | ham/promo | no | اپلیکیشن خرید روزانه: نصب کنید و ۱۰۰٬۰۰۰ تومان اعتبار هدیه بگیرید! لینک نصب: app.example.ir/get. فقط تا پایان هفته. |  |
| adv_080 | spam/promo | ham/promo | no | نمایشگاه خودرو: خودروهای صفر با پیش‌پرداخت ۳۰۰٬۰۰۰٬۰۰۰ تومان و اقساط ۴۸ ماهه. مشاوره: auto.example.ir/offer یا ۰۲۱-****۷۷۰۰ |  |
| adv_024 | ham/bank | ham/otp | yes | بانك ملت: انتقال ۷۵٬۰۰۰٬۰۰۰ ریال به حساب ****۸۸۲۱ در صف تایید است. اگر شما ثبت نکرده‌اید فوراً با ۰۲۱-****۸۸۹۹ تماس بگیرید. کد تایید را به کسی ندهید. |  |
| adv_036 | ham/delivery | ham/government | yes | گمرک ایران: بسته بین‌المللی شما به شماره ****۳۲۱۸ نیاز به ترخیص دارد. هزینه رسمی ۱٬۱۰۰٬۰۰۰ ریال است و پرداخت فقط از customs.example.ir/clear انجام می‌شود؛ کارت یا CVV … |  |

## Tiny hashed MLP

### test (39 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| ez_test_phishing_013_04 | spam/phishing | ham/personal | no | اگه سفارش پستی داری این پیام رو از دست نده: پیک دو بار سراغت اومده و نبودی. هزینه رزرو مجدد ۶۵٫۰۰۰ تومان هست که باید همین امروز از سایت پرداخت بشه؛ بعد از پرداخت، کد پ… |  |
| ez_test_phishing_013_06 | spam/phishing | ham/phishing | no | با سلام، پست ایران ارسال ۸۸۳۲۲۴۱۰ امروز انجام نشد چون آدرس نامشخص بود. برای هماهنگی دوباره لطفا فقط کارمزد پیک ۴۱۵۰۰ تومان را از لینک زیر پرداخت و اطلاعات کارت را ثبت … |  |
| ez_test_phishing_014_04 | spam/phishing | ham/phishing | no | با سلام، مشاور املاك محترم: واحد ٩٥ متری نوساز با ودیعه ٤٠٠٠٠٠٠ هزار ریال در دسترس شد. از آنجا که چنين قيمتي تکرار نمیشود، براي رزرو كافيست مبلغ ٢٠٠٠ هزار تومان را به … |  |
| ez_test_phishing_015_04 | spam/phishing | ham/phishing | no | گزارش مهم از اپراتور رایتل: احراز هویت شما منقضی شده و تا 1399/12/30 (فقط 3 روز) فرصت دارید از طریق وبسایت رسمی نسبت به تمدید آن اقدام کنید در غیر این صورت شماره 09xx*… |  |
| ez_test_phishing_016_02 | spam/phishing | ham/phishing | no | يادآوري مهم از سامانه مديريت درآمد: جریمه مالیاتی شما مشمول بخشودگي تا ۱۴۰۵/۰۹/۳۰ میشود. پس از ورود به id.pay-taxes.invalid کد پیامکی دریافتی را وارد نماييد تا پرونده … |  |
| ez_test_phishing_016_03 | spam/phishing | ham/phishing | no | اطلاعيه: مهلت بخشودگي جرائم مالياتي ٤٨ ساعت ديگر تمام ميشود. مبلغ 1,250,000 ريال بدهي شما در صورت تسويه الان بدون جرائم محاسبه ميگردد. پرداخت: hamrah.maliat.example.or… |  |

### adversarial (3 recorded errors; showing 3)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| adv_074 | spam/promo | ham/promo | no | مؤسسه اعتباری آسان: وام فوری تا سقف ۲۰۰٬۰۰۰٬۰۰۰ تومان با اقساط ۳۶ ماهه. شرایط در loan.example.ir/offer. این پیام تبلیغاتی است. |  |
| adv_076 | spam/promo | ham/promo | no | آموزشگاه زبان آسان: ثبت‌نام ترم زمستان با ۳۰٪ تخفیف تا ۱۰ دی. ظرفیت محدود. اطلاعات: lang.example.ir/enroll یا ۰۲۱-****۲۲۳۳ |  |
| adv_078 | spam/promo | ham/promo | no | اپلیکیشن خرید روزانه: نصب کنید و ۱۰۰٬۰۰۰ تومان اعتبار هدیه بگیرید! لینک نصب: app.example.ir/get. فقط تا پایان هفته. |  |

## E5-small + LogReg

### test (40 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| ez_test_bank_017_06 | ham/bank | spam/phishing | yes | سبز شد! پرداخت قبض عوارض شهرداری 1,250,000 تومان از کارت ۶۰۳۷****3371 موفق بود. کد رهگیری ۵۹۰۴۱. مشاهده رسید: khavar-mianeh.example.invalid/bill |  |
| ez_test_bank_018_05 | ham/bank | spam/phishing | yes | مشترک گرامی، خرید شما به مبلغ ۵۴۰,۰۰۰ ریال از کارت بانک سرمایه ۶۰۳۷****۵۴۳۲ با موفقیت انجام شد. رسید الکترونیکی: example.org/invoice/sarmayeh . در صورت عدم اطلاع از ای… |  |
| ez_test_bank_019_06 | ham/bank | spam/bank | yes | فرصت ويژه سپرده‌گذاری در بانك سینا با سود سالانه ۳۰٪ و جایزه! پیش از ۱۴۰۴/۱۰/۱۰ اقدام كنيد: sina.example.com/offer — ظرفیت محدود! |  |
| ez_test_delivery_008_03 | ham/delivery | spam/delivery | yes | [هشدار مهلت] پست پيشتاز: مرسوله ي شما 24 ساعت ديگر از لاكر شماره 12 برداشته نميشود در صورت عدم برداشت به مبدأ عودت داده ميشود. كد: 55-9031 / لينك: express.example.ir/p… |  |
| ez_test_operator_012_04 | ham/operator | spam/operator | yes | رایتل / هشدار اتمام امتیاز: فقط ۳ روز تا حذف ۶۴ امتیاز وفاداری شما باقی مانده. جهت تبدیل به بسته اینترنت رایگان روی لینک زیر بزنید: https://rightel.example.net/loyalty… |  |
| ez_test_phishing_015_04 | spam/phishing | ham/phishing | no | گزارش مهم از اپراتور رایتل: احراز هویت شما منقضی شده و تا 1399/12/30 (فقط 3 روز) فرصت دارید از طریق وبسایت رسمی نسبت به تمدید آن اقدام کنید در غیر این صورت شماره 09xx*… |  |

### adversarial (11 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| adv_011 | ham/bank | spam/bank | yes | بانک ملت به مناسبت سالگرد: تا ۲٪ کش‌بک روی خریدهای اینترنتی، سقف پاداش ۵۰۰٬۰۰۰ تومان. شرایط در mellat.example.ir/cashback. هیچ کد یا رمزی درخواست نمی‌شود. |  |
| adv_015 | ham/bank | spam/bank | yes | بانک رفاه کارگران: قسط شماره ۴ تسهیلات شما به مبلغ ۳٬۲۰۰٬۰۰۰ تومان تا ۱۵ دی سررسید است. پرداخت از درگاه refah.example.ir/installment بدون درخواست کارت یا CVV. |  |
| adv_041 | ham/government | spam/phishing | yes | پليس راهور: جريمه پارك غيرمجاز خودرو پلاك ***۱۲ب مبلغ 550,000 تومان است. پرداخت از rahovar.example.ir/fine. هيچ درگاهي از شما CVV يا رمز پويا نمي‌خواهد. |  |
| adv_054 | spam/phishing | ham/phishing | no | بانک رفاه: رسید تراکنش شما آماده است. برای مشاهده فایل، اپلیکیشن receipt-bank.invalid/app.apk را نصب کنید و اطلاعات کارت را وارد نمایید. |  |
| adv_061 | spam/phishing | ham/operator | no | ایرانسل: تبریک! سیمکارت شما در قرعه‌کشی برنده ۵۰ گیگ اینترنت و ۵۰۰٬۰۰۰ تومان شد. برای دریافت، کارت بانکی و OTP را در irancell-prize.invalid وارد کنید. |  |
| adv_078 | spam/promo | ham/promo | no | اپلیکیشن خرید روزانه: نصب کنید و ۱۰۰٬۰۰۰ تومان اعتبار هدیه بگیرید! لینک نصب: app.example.ir/get. فقط تا پایان هفته. |  |

## Qwen3.5-0.8B base zero-shot

### test (100 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| ez_test_bank_011_03 | ham/bank | spam/phishing | no | مشترک گرامي، برداشت مبلغ 1,200,000 ریال از حساب 100-******-* شما به مقصد کارت ٦٠٣٧****٩٨٧٤ ثبت شد. سپه بانک | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "saderat",
  "amount": 1200000
} |
| ez_test_bank_012_01 | ham/bank | spam/phishing | no | پست بانک؛ کارت جدید شما با کد ۴۸۲۹۱ آماده تحویل است. لطفاً با کارت شناسایی به شعبه مراجعه فرمایید. پاسخگویی: ۰۲۱-۶۴۵۵**** | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "melli",
  "amount": null
} |
| ez_test_bank_012_03 | ham/bank | spam/promo | no | پست بانک - کارت جایگزین شما صادر شد و در شعبه منتظر تحویل است. کد: ٢٦٤٨٣٠. ساعات مراجعه ٨ صبح تا ٤ عصر. | raw: {
  "label": "spam",
  "category": "promo",
  "bank": "post_bank"
} |
| ez_test_bank_012_04 | ham/bank | spam/promo | no | احتراماً، کارت جدید شما با شماره 6037****4812 در شعبه پست بانک تحویل داده نشده است. لطفا تا ۱۴۰۵/۰۱/۱۵ با کد 09847 مراجعه کنید. | raw: {
  "label": "spam",
  "category": "promo",
  "bank": "post_bank",
  "amount": null
} |
| ez_test_bank_012_05 | ham/bank | spam/promo | no | كارت شما تمدید شد. جهت دريافت به شعبه پست بانك با كد ۵۵۴۱۲ و مدارك شناسايي مراجعه نماييد. با تشكر | raw: {
  "label": "spam",
  "category": "promo",
  "bank": "saderat"
} |
| ez_test_bank_013_01 | ham/bank | spam/phishing | no | بانک قرض‌الحسنه رسالت مشترک گرامی، پیش‌پذیرش وام شما صادر شده است. برای مشاهده جزئیات وارد اپلیکیشن رسالت شوید. کد: R-۴۵۸۲۱ | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "saderat",
  "amount": null
} |

### adversarial (68 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| adv_001 | ham/otp | spam/phishing | yes | بانک ملی: کد تایید ورود شما ۴۸۲۹۱۷ است. این کد را حتی به کارکنان بانک ندهید. در صورت درخواست نبودن با ۰۲۱-****۴۳۲۱ تماس بگیرید. | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "melli",
  "amount": null
} |
| adv_002 | ham/otp | spam/promo | yes | بانك ملت؛ رمز يكبارمصرف انتقال 739204 براي مبلغ 12,500,000 ريال. اگر شما درخواست نكردهايد فوراً با پشتيباني 021-****8899 تماس بگيريد. | raw: {
  "label": "spam",
  "category": "promo",
  "bank": "melli",
  "amount": 12500000
} |
| adv_003 | ham/otp | spam/phishing | yes | سامان: كد ٨٩٢٤٦١ براي خريد اينترنتي 3,400,000 ريال. هرگز كد را با كسي به اشتراك نگذاريد. امنيت حساب: saman.example.ir/security | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "saman",
  "amount": null
} |
| adv_004 | ham/otp | spam/promo | yes | فروشگاه آنلاین: کد ورود شما ۵۹۳۸۲۱ است. اگر این درخواست از طرف شما نبود، از لینک login.example.ir/help برای امنیت حساب استفاده کنید. کد را افشا نکنید. | raw: {
  "label": "spam",
  "category": "promo",
  "bank": "saderat",
  "amount": null
} |
| adv_006 | ham/otp | spam/phishing | yes | درگاه ملی خدمات دولت: کد یکبارمصرف ورود شما ۶۲۹۴۰۱ است. اگر وارد نشده‌اید، از mygov.example.ir/report اطلاع دهید. کد را برای هیچکس ارسال نکنید. | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "saderat",
  "amount": null
} |
| adv_007 | ham/otp | spam/phishing | yes | بانك تجارت؛ كد پيامكي ٥٦١٢٣٤ براي خريد اينترنتي مبلغ ۱٬۸۵۰٬۰۰۰ تومان. اين كد محرمانه است و نبايد به كسي گفته شود. پشتيباني 021-****1122 | raw: {
  "label": "spam",
  "category": "phishing",
  "bank": "melli",
  "amount": 1850000
} |

## Qwen3.5-0.8B QLoRA fine-tuned

### test (14 recorded errors; showing 6)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| ez_test_government_007_05 | ham/government | spam/phishing | yes | توجه! آخرین اطلاع‌رسانی: حق بیمه همگانی سال ۱۴۰۰ معادل 9450000 ريال برای شما محاسبه شده. جهت صدور دفترچه به goo.example.invalid/bimeh بروید. در غیر این صورت از پوشش خا… | raw: {"label":"spam","category":"phishing","bank":null,"amount":9450000} |
| ez_test_phishing_014_04 | spam/phishing | ham/service | no | با سلام، مشاور املاك محترم: واحد ٩٥ متری نوساز با ودیعه ٤٠٠٠٠٠٠ هزار ریال در دسترس شد. از آنجا که چنين قيمتي تکرار نمیشود، براي رزرو كافيست مبلغ ٢٠٠٠ هزار تومان را به … | raw: {"label":"ham","category":"service","bank":null,"amount":2000000} |
| ez_test_phishing_018_06 | spam/phishing | ham/bank | no | گزارش احراز هویت ناقص برای حساب IR** **** **** **** **** ** در بانک پارسیان ثبت شد. مهلت تکمیل اطلاعات: امروز ساعت 20:00. پس از این زمان کارت ۶۲۱۹-****-****-1234 غیرقا… | raw: {"label":"ham","category":"bank","bank":"parsian","amount":null} |
| ez_test_phishing_023_05 | spam/phishing | ham/bank | no | Dear customer / مشترک عزیز: صورتحساب ۱۴۰۵/۰۹/۳۰ حسابتان در بانک سینا ثبت شد. نسخه PDF فقط از طریق برنامه رسمی در دسترس است؛ لینک دانلود: sina-app.example.net/v2 رمز فا… | raw: {"label":"ham","category":"bank","bank":"sina","amount":null} |
| ez_test_promo_020_03 | spam/promo | ham/service | no | [زبان آسان] كلاس‌های آنلاين آيلتس از ١٥ اسفند شروع ميشه. تخفيف پيش‌ثبت‌نام ٣٠ درصد براي ٢٠ نفر اول. اطلاعات: ielts.example.com/register | raw: {"label":"ham","category":"service","bank":null,"amount":null} |
| ez_test_promo_020_06 | spam/promo | ham/service | no | يادآوري: مهلت استفاده از كد تخفيف 25 درصدي دوره‌هاي فرانسه زبان آسان فردا تمام ميشه. كد: ASAN25 - ثبت‌نام در asan.example.org | raw: {"label":"ham","category":"service","bank":null,"amount":null} |

### adversarial (1 recorded errors; showing 1)

| id | true | predicted | hard_neg | SMS (truncated) | note |
|---|---|---|---|---|---|
| adv_078 | spam/promo | ham/service | no | اپلیکیشن خرید روزانه: نصب کنید و ۱۰۰٬۰۰۰ تومان اعتبار هدیه بگیرید! لینک نصب: app.example.ir/get. فقط تا پایان هفته. | raw: {"label":"ham","category":"service","bank":null,"amount":100000} |
