# Pezo v0.8.0 Master Upgrade Plan — خارطة الطريق الشاملة (3 مراحل)

> **المستودع:** `mngx808/pezo`  
> **الهدف:** ترقية Pezo من `v0.7.0` إلى `v0.8.0` عبر 3 مراحل متكاملة بحيث تبني كل مرحلة فوق سابقتها دون تراجعات أو تكرار في العمل.

---

## حالة المراحل

| المرحلة | العنوان | الحالة |
|---|---|---|
| **Phase 1** | المحرك الأساسي، البحث الحقيقي في الإنترنت وإصلاح جميع أعطال الجهاز | ✅ مكتملة ومُتحقق منها (Completed & Verified) |
| **Phase 2** | واجهة فاتحة بمستوى Antigravity، استوديو المظهر، البطاقات التفاعلية، وإصلاح التشغيل التلقائي + WakeLock | ✅ مكتملة ومُتحقق منها (Completed & Verified) |
| **Phase 3** | القوة الكاملة للوكيل وإصدار `v0.8.0` النهائي | ✅ مكتملة ومُتحقق منها — تم إصدار v0.8.0 (Completed & Verified — v0.8.0 Released) |

> **إثبات التحقق الآلي للمرحلة الأولى (Phase 1 Verification):**
> - **اختبارات Rust (`cargo test --workspace`):** `37 passed; 0 failed` (تشمل البحث الحي `web_search`، السقوط الاحتياطي عند `202`/`429`، الأصوات الـ 6 وتنقية المسارات/Markdown، قواعد منع تخمين الاسم ومنع المسارات الخام، رفض MCP غير المصادق `github`/`canva`، وتوجيه المزودين المخصصين).
> - **اختبارات Android (`gradle --no-daemon testDebugUnitTest`):** `19 passed; 0 failed` (تشمل `VoiceAndSpeechTest`: 6، `BrowserOmniboxTest`: 2، `UiVisualQaTest`: 9 مع فحص `USAGE_MEDIA`، `SeekBar`، مدخل `OpenCode / agy`، اتجاه `LTR` للمتصفح، المزودين المخصصين، حالات MCP الصريحة، وتبديل اللغة `ar`/`en`، `PezoApiClientTest`: 1، `SmartKeyDetectorTest`: 1).
>
> **إثبات التحقق الآلي للمرحلة الثانية (Phase 2 Verification):**
> - **اختبارات Rust (`cargo test --workspace`):** `38 passed; 0 failed` (تُضاف `phase2_light_dark_presets_bubble_style_and_mascot_persist` مع الحفاظ الكامل على جميع اختبارات المرحلة الأولى، وإرجاع `code_diffs` و`web_sources` في `ChatReply`).
> - **اختبارات Android (`gradle --no-daemon testDebugUnitTest`):** `26 passed; 0 failed; 0 errors; 0 skipped` (`PezoForegroundServiceTest`: 2، `MarkdownBiDiRendererTest`: 3، `SessionArtifactStoreTest`: 1، `UiVisualQaTest`: 10 تشمل Light `Paper`/`Ivory`/`Sky` وDark `Obsidian`/`Emerald` بتباين WCAG >= 4.5 و`AppearanceStudioActivity` وبطاقات المستند/الفرق و`📚 N`، `VoiceAndSpeechTest`: 6، `BrowserOmniboxTest`: 2، `PezoApiClientTest`: 1، `SmartKeyDetectorTest`: 1).
>
> **إثبات التحقق الآلي للمرحلة الثالثة وإصدار `v0.8.0` (Phase 3 Verification):**
> - **اختبارات Rust (`cargo test --workspace`):** `47 passed; 0 failed; 0 ignored` (تشمل `attachments` للصور و`/FlateDecode` PDF واقتطاع UTF-8، و`turn_tracker` و`phase3_cancel_aborts_turn_immediately_without_running_tools`، وضغط السياق وأوامر `/slash`، و`backup` بدون تسريب مفاتيح API ومنع Zip-Slip، و`phase3_http_endpoints_work_end_to_end`).
> - **اختبارات Android (`gradle --no-daemon testDebugUnitTest`):** `36 passed; 0 failed; 0 errors; 0 skipped` (`Phase3FeaturesTest`: 6، `ScheduledTasksSafetyTest`: 3، `UiVisualQaTest`: 11 تشمل `renderAndVerify13Phase3Features` واللقطات `18`–`20`، `VoiceAndSpeechTest`: 6، `MarkdownBiDiRendererTest`: 3، `PezoForegroundServiceTest`: 2، `BrowserOmniboxTest`: 2، `SessionArtifactStoreTest`: 1، `PezoApiClientTest`: 1، `SmartKeyDetectorTest`: 1).
> - **ملاحظة صادقة:** التحقق تم آلياً عبر `cargo test` وRobolectric Visual QA وGitHub Actions CI (لم يُجرَ اختبار على هاتف فعلي داخل هذه البيئة).

---

## Phase 1 — Core Engine, Real Internet Search & Fixing All Functional Device Bugs

1. **بحث إنترنت حقيقي متعدد البدائل (`web_search` في `pezo-core`):**
   - متاح في جميع الأوضاع: `chat` و`learn` و`plan` و`tasks`.
   - سلسلة احتياطية من 3 طبقات:
     1. **طبقة المفاتيح المجانية الاختيارية:** `TAVILY_API_KEY`، `CONTEXT_DEV_API_KEY`، `BRAVE_API_KEY` (مخزنة بأمان في `SecureKeyStore` و`SecretVault`).
     2. **طبقة صفر-مفاتيح الافتراضية:** DuckDuckGo HTML (مع User-Agent حقيقي وكشف صريح لـ `202`/`429`) → SearXNG JSON (عند ضبط `SEARXNG_URL`) → Bing RSS (للاستعلامات الإنجليزية/ASCII فقط لتفادي تشويه النتائج العربية) → Wikipedia API (`ar` / `en` مع fallback إلى `opensearch`) → DuckDuckGo Instant Answer JSON.
     3. **طبقة WebView الاحتياطية:** عند حجب البحث بدون رأس على الجوال واتصال `BrowserActivity`، يُفوَّض الاستعلام عبر `BrowserBridge` (`search_web`) لجلب أعلى النتائج النظيفة.
   - المخرج الموحّد: `WebSearchResult { query, tier_used, provider_used, fallback_chain_tried, results: [{ title, url, snippet, source }] }`.

2. **إصلاح المتصفح المشترك (`BrowserActivity.kt`):**
   - توجيه ذكي من شريط العنوان (`resolveOmniboxInput`): أي نص عربي أو مسافات أو بدون نطاق صالح يتحول تلقائياً إلى `https://www.google.com/search?q=...` (صفر `xn--` أو `ERR_NAME_NOT_RESOLVED`).
   - فرض اتجاه `LTR` على حقل الرابط، وإضافة أزرار التنقل (`رجوع`، `تقدم`، `تحديث`، `الرئيسية`) وشريط تقدم حي وصفحة بداية عربية مع اختصارات (`Google`، `GitHub`، `YouTube`).

3. **إعادة هندسة الصوت والقراءة بصوت عالٍ (`voice.rs` + `VoiceController.kt`):**
   - توجيه التشغيل صراحة عبر `AudioAttributes.USAGE_MEDIA` (`STREAM_MUSIC`) + تضخيم `LoudnessEnhancer` الآمن (+6dB عند الدعم).
   - تنظيف النص قبل النطق لإزالة رموز Markdown (`###`, `**`, `---`) والأكواد والروابط والمسارات الخام (`/home/...`, `crates/...`, `android/...`).
   - تجميع المقاطع بسلاسة مع إزالة ترويسات ID3v2 الزائدة في المقاطع اللاحقة لتشغيل متصل بلا تقطيع وحساب دقيق لمدة الصوت.
   - دعم **6 أصوات Edge Neural**: `ar-EG-SalmaNeural` (سلمى - مصري)، `ar-EG-ShakerNeural` (شاكر - مصري)، `ar-SA-ZariyahNeural` (زارية - خليجي)، `ar-SA-HamedNeural` (حامد - خليجي)، `en-US-AriaNeural`، `en-US-GuyNeural`.
   - مؤشر تحميل فوري عند الضغط على تشغيل، وشريط `SeekBar` بعرض كامل مع الزمن وسرعة التشغيل والإيقاف المؤقت/الاستئناف، واستمرار التشغيل في الخلفية عبر `PezoForegroundService`.

4. **إصلاح مصداقية اتصالات MCP + واجهة سهلة للمزودين المخصصين:**
   - إزالة التشغيل الوهمي (`MobileBridge` المزيف) وتقسيم خوادم MCP إلى 3 حالات عربية صريحة:
     1. **جاهز محلياً (بدون ربط)**
     2. **يحتاج مفتاح/توكن (مثل GitHub):** يفتح حوار إعداد عربي مع رابط داخل `BrowserActivity` وحقل توكن وفحص HTTP حقيقي قبل السماح بـ `متصل`.
     3. **يحتاج ربط OAuth (مثل Canva):** تعطيل المفتاح وعرض شارة صريحة **"يتطلب إعداد OAuth — غير مفعّل بعد"**.
   - إضافة بطاقة واضحة في `ApiKeysSettingsActivity` لإضافة/تعديل/اختبار/حذف مزودي OpenAI-compatible مخصصين (`OpenRouter`, `OpenCode Zen`, `DeepSeek`, `Together`, وغيرها).

5. **مدخل مباشر ومرئي لمدير `OpenCode / agy` CLI:**
   - عنصر رئيسي في القائمة الجانبية + زر سريع في شريط الأدوات العلوي فوق حقل الكتابة باسم **"أدوات CLI (OpenCode / agy)"** يفتح مباشرة تبويب `CLI Manager` مع عرض الحالة العربية، مؤشر التقدم، التحقق من `SHA-256`، والأخطاء الصريحة.

6. **قواعد النواة الصارمة والتعريب الكامل الافتراضي:**
   - قواعد إلزامية ثابتة في System Prompt (`agent.rs`):
     - منع تخمين أو اختراع اسم المستخدم من الأخطاء الإملائية أو الصوتية وعدم مناداته بأي اسم إلا إذا قال صراحة `"اسمي ..."` وطلب حفظه.
     - منع عرض المسارات الداخلية الخام للملفات في المحادثة العادية إلا عند طلب المستخدم صراحة.
   - تعريب جميع الشاشات والحوارات والإعدادات افتراضياً مع زر تبديل **`العربية / English`** في الإعدادات.

---

## عقود الربط النظيفة لـ Phase 2 و Phase 3 (Contract Points)

- **`UiConfig` (`/app/ui-config`):** يحتوي الآن `language` (`"ar"`/`"en"`), `default_voice`, `speech_rate`, `theme_preset`, `font_scale`, `density` — جاهز لتوسعة Phase 2 بثيمات (`paper`, `ivory`, `sky`) وأنماط الفقاعات والخطوط.
- **`WebSearchResult` (`/web/search` & `ToolCall::WebSearch`):** يعيد `results: [{ title, url, snippet, source }]` — جاهز مباشرة لتبويب الروابط (Links) في شريط الـ Artifacts بـ Phase 2.
- **`VoiceController.playbackState` (`StateFlow<PlaybackState>`):** موحّد على مستوى `PezoApp` — جاهز لتكامل Phase 2 مع الفقاعات التفاعلية والـ Composer العائم.
- **`CustomProviderConfig` (`/config/custom-providers`):** مربوط مباشرة بـ `MultiLlmRouter` والـ Model Picker ومخزن `SecureKeyStore` — جاهز لإدارة الموديلات المتقدمة وقياس السياق في Phase 3.

---

## Phase 2 — Antigravity-Grade Light UI, Appearance Studio & Interactive Cards (مكتملة ✅)
- **إصلاح التشغيل التلقائي + إشعار WakeLock بأسلوب Termux:** حذف `BootReceiver`، إزالة `RECEIVE_BOOT_COMPLETED` (بما فيها المنقولة من `WorkManager` عبر `tools:node="remove"`)، إرجاع `START_NOT_STICKY`، إضافة `WAKE_LOCK` مع زر `تفعيل قفل منع السكون` ↔ `تحرير قفل منع السكون` (مُطفأ افتراضياً) وزر `خروج` نظيف وأيقونة بيزو الأحادية `ic_pezo_notification`.
- ثيمات فاتحة (`Paper`, `Ivory`, `Sky`) + داكنة (`Obsidian`, `Emerald`) + تلقائي النظام + `AppearanceStudioActivity` (أنماط الفقاعات، الكثافة، الخطوط، وتميمة `PezoMascotView` التفاعلية بحالاتها الأربع) مربوطة ثنائياً بـ `update_ui_config`.
- ترقية `Markwon 4.6.2` بدعم RTL عربي صحيح + شرائح BiDi للكود السطري (`\u2066...\u2069` و`RoundedCodePillSpan`) + بطاقات كود `LTR` بزر `نسخ` + روابط قابلة للنقر تفتح في `BrowserActivity`.
- فقاعات محادثة قابلة للتحديد (`textIsSelectable`) مع شريط إجراءات (`نسخ` / `تعديل وإعادة إرسال` للمستخدم، `نسخ` / `إعادة توليد` / `تشغيل الصوت` لبيزو).
- شريط Artifact علوي دائم للجلسة (`📚 N` عبر `SessionArtifactStore` بأربعة تبويبات: Docs، Images/SVGs، Links، Code Diffs).
- بطاقات `Doc Card` و`1 ملف معدّل` Diff cards (مع عارض فرق ملوّن وزر `تراجع`) + Composer عائم وزر النزول لأسفل (`↓`).

---

## Phase 3 — Full Agentic Power & v0.8.0 Release (مكتملة ✅ — تم إصدار v0.8.0)
- مرفقات `+` الكاملة (كاميرا، صور مصغرة لموديلات VL بضغط آمن، استخراج نصوص PDF بما يشمل `/FlateDecode`، وملفات كود/نص مع حارس الحجم وUTF-8).
- استقبال Android "Share to Pezo" (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) + تصدير الـ Artifacts إلى `Downloads/Pezo/` أو المشاركة عبر `FileProvider` بنقرة واحدة.
- شريط خطوات تنفيذ الوكيل الحي القابل للتوسيع + زر إيقاف فوري أحمر (`Stop`) يقطع تيار HTTP/LLM ويلغي الأدوات المعلقة فوراً بدون تعليق الواجهة.
- إدارة متعددة للمحادثات (جديد، بحث في العناوين والمحتوى، إعادة تسمية، حذف بتأكيد، وتواريخ) + عداد استخدام السياق (`%` والتوكنات) وزر **ضغط السياق**.
- قائمة أوامر ومهارات سريعة `/slash` عائمة (`/تلخيص`, `/بحث`, `/فحص`, `/فلتر`, `/مهمة`, `/ضغط` + مهارات `pezo_brain.db`).
- شاشة المهام المجدولة عبر `WorkManager` مع التزام أمني صارم: عند **0 مهام نشطة** لا يعمل أي عامل في الخلفية ولا يفتح بيزو تلقائياً.
- نسخ احتياطي واستعادة محلية بصيغة `.zip` عبر SAF (بدون تصدير أي مفتاح API خام ومع حماية Zip-Slip) + فاحص تحديثات GitHub Releases + جاهزية CI لتوقيع Keystore الثابت مع سقوط آمن لـ debug signing.
