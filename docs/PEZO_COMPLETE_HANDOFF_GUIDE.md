# الدليل التقني الشامل لمشروع Pezo (بيزو) — من الألف إلى الياء (v0.6.0)

> **الغرض من هذا الملف:** مرجع هندسي وتشغيلي كامل يغطي كل تفاصيل مشروع **Pezo** (الرؤية، المعمارية، كود Rust، تطبيق Android Kotlin، قاعدة البيانات العصبية SQLite، منظومة الموديلات والنبضة الحية، متجر الـ MCP والعزل، الصوتيات، دائرة العمل الذاتية الـ 10 مراحل، أوامر البناء والنشر، والملاحظات الفنية الحرجة) حتى يتمكن أي مطوّر أو وكيل ذكاء اصطناعي من استكمال التطوير فوراً دون أي لبس أو مشاكل.

---

## 1. نظرة عامة على المشروع وهويته

- **اسم المشروع:** `Pezo` (بيزو) — وكيل ذكاء اصطناعي مستقل (Autonomous AI Agent) خفيف الوزن، يعمل محلياً على الهاتف (`Android ARM64`) وسطح المكتب (`Linux/macOS`) بدون الحاجة لسيرفر سحابي وسيط.
- **الإصدار الحالي:** `v0.6.0` (`versionCode = 7` على أندرويد، `workspace.package.version = "0.6.0"` في Rust).
- **المستودع الرسمي (GitHub):** `https://github.com/mngx808/pezo`
  - الفرع الرئيسي للكود: `main`
  - فرع ملفات الإصدارات المباشرة: `releases` (يحتوي على `pezo-v0.6.0-arm64-standalone.apk`)
  - صفحة الإصدار: `https://github.com/mngx808/pezo/releases/tag/v0.6.0`
- **الفلسفة التصميمية (Zero Bloat + Standalone First):**
  - نواة التنفيذ مكتوبة بالكامل بلغة **Rust** وتُترجم لثنائي ARM64 (`libpezo_core.so` بحجم ~7.1 MB) مُضمّن مباشرة داخل APK أندرويد (`jniLibs/arm64-v8a/libpezo_core.so`)؛ يعمل التطبيق بالكامل داخل الهاتف على `127.0.0.1:7420` (Loopback فقط).
  - تطبيق أندرويد مكتوب بـ **Kotlin Native + XML ViewBinding + Material 3** (بدون Flutter أو React Native أو مكتبات ثقيلة)، وحجم الـ APK النهائي المستقل ~10.9 MB فقط.
  - **أمان صارم:** لا توجد أي مفاتيح API مدمجة في الكود؛ المفاتيح تُحفظ مشفّرة داخل `Android Keystore / EncryptedSharedPreferences (AES-256-GCM)` وتُزامن مع خزنة `.env` بصلاحيات `0600` في النواة، ولا تُعاد قيمها أبداً عبر HTTP.
- **شخصية بيزو (Mascot & Visual Identity):**
  - ثيم داكن `Obsidian Dark` (شبيه بتطبيقات الوكلاء الاحترافية مثل Claude / ChatGPT / Antigravity) مع دعم كامل للغتين العربية (`RTL`) والإنجليزية (`LTR`).
  - وجه بيزو بدون هوائي علوي، **العين اليمنى زرقاء خماسية** و**العين اليسرى أرجوانية**، وتتغير أوضاعه وتأثيراته داخل التطبيق عبر 5 أوضاع عمل (`PezoMode`): `Chat` (عادي)، `Thinking` (تفكير)، `Study` (دراسة)، `Work` (شغل)، `Code` (برمجة).

---

## 2. المعمارية الكلية للنظام (System Architecture)

```mermaid
flowchart TD
    subgraph Android["Android Native App (Kotlin + Material 3)"]
        UI["Activities: Main, Keys, MCP Store, Neural Brain"]
        Vault["SecureKeyStore (AES-256-GCM + SmartKeyDetector)"]
        VoiceUI["VoiceController (AudioRecord + MediaPlayer)"]
        BG["PezoForegroundService + PezoCheckpointWorker (15m)"]
        Sync["BrainSyncManager (state.json + pezo_brain.db)"]
        Client["PezoApiClient (HTTP 127.0.0.1:7420)"]
    end

    subgraph Core["Embedded Rust Core (libpezo_core.so / pezo-cli)"]
        API["Axum REST API (127.0.0.1:7420)"]
        Agent["Agent Core + 10-Step Autonomous Loop"]
        LLM["Multi-Provider LLM Router + Live Pulse + Auto Vision/ImageGen"]
        Brain["Neural Brain (SQLite + Spreading Activation + Self-Learning)"]
        MCP["MCP Catalog (1,050+) + Per-MCP Sandbox / MobileBridge"]
        Safety["Safety Gate + 3-Retry Cap"]
        VoiceCore["Bilingual Voice Engine (Edge Neural TTS + Gemini/Groq STT)"]
        WebTG["Obscura Web Reader + Telegram Bot"]
        Secrets["SecretVault (.env 0600 Allowlist)"]
    end

    UI --> Client
    UI --> Vault
    UI --> VoiceUI
    BG -->|"spawns libpezo_core.so serve"| API
    BG --> Sync
    Client --> API
    API --> Agent
    API --> MCP
    API --> VoiceCore
    API --> WebTG
    API --> Secrets
    Agent --> LLM
    Agent --> Brain
    Agent --> MCP
    Agent --> Safety
```

### كيف يعمل التطبيق بشكل مستقل على أندرويد (Standalone Execution Flow)
1. عند تشغيل التطبيق، يبدأ `PezoForegroundService` كخدمة أمامية بإشعار دائم (لمنع Android Doze من قتل الوكيل).
2. يقرأ `PezoForegroundService` مسار `applicationInfo.nativeLibraryDir + "/libpezo_core.so"` (بفضل `useLegacyPackaging = true` في `build.gradle.kts` يستخرج أندرويد الملف التنفيذي بصلاحية التنفيذ) ويشغّل النواة بالأمر:
   `libpezo_core.so serve --bind 127.0.0.1:7420`
   مع توجيه `PEZO_WORKSPACE` إلى مجلد التطبيق الداخلي `filesDir/pezo_workspace`.
3. ينفّذ `PezoCheckpointWorker` (عبر `WorkManager`) فحصاً دورياً كل 15 دقيقة لضمان استمرارية الخدمة ومزامنة `state.json` و`pezo_brain.db`.
4. يتصل التطبيق بالـ API المحلي عبر `PezoApiClient` على `http://127.0.0.1:7420` (مسموح لـ `127.0.0.1` و`localhost` فقط في `network_security_config.xml`).

---

## 3. خريطة المستودع والملفات الكاملة (Repository Map)

### أ) نواة Rust (`crates/`)
- `Cargo.toml` — تعريف مساحة العمل (`pezo-core` و`pezo-cli`)، الإصدار `0.6.0`، وإعدادات البناء المصغّر (`opt-level = "s"`, `lto = "thin"`, `strip = true`, `panic = "abort"`).
- `crates/pezo-core/src/`:
  - `lib.rs` — تصدير الوحدات العامة لنواة بيزو.
  - `config.rs` — تحميل الإعدادات من البيئة/`.env`، الموديلات الافتراضية المحدّثة لعام 2026، مسار العمل، حدود الذاكرة والـ MCP.
  - `error.rs` — أنواع الأخطاء الموحدة (`PezoError`) عبر `thiserror`.
  - `agent.rs` — العقل المدبر (`PezoAgent`): إدارة الدردشة، حقن الذاكرة والمهارات ووعي الوكيل بمفاتيحه، توليد الصور والمراجعة التلقائية بالرؤية، ودائرة العمل الذاتية المستمرة من 10 مراحل.
  - `api.rs` — خادم `Axum` المحلي (أكثر من 40 Endpoint لـ Chat، Models Pulse، Sessions، Memory Graph، Learning Rules، Skills، MCPs، Voice، Web، Telegram، Keys، Sync، Loop Status).
  - `llm.rs` — عميل النماذج متعدد المزوّدين (`LlmClient`)، فلتر موديلات الدردشة فقط (`is_chat_capable_model`)، النبضة الحية المتوازية (`pulse_models`)، الإصلاح الذاتي عند أخطاء `404/400`، الرؤية (Vision)، وتوليد الصور (`generate_image`).
  - `brain.rs` — الذاكرة العصبية بـ SQLite (`NeuralBrain`): الجداول الـ 9، خوارزمية **Spreading Activation** للاستدعاء العصبي، إدارة جلسات الدردشة المستمرة (`ensure_session_with_id`)، التعلم الذاتي التلقائي بالعربي والإنجليزي، وتسجيل دروس الأخطاء (`record_error_lesson`).
  - `mcp_catalog.rs` — فهرس الـ 1,050+ MCP في SQLite، ترتيب الشهرة (`famous_popularity_rank`) لإظهار الـ MCPs المشهورة أولاً، والمزامنة مع السجل العام (`registry/mcp_catalog.json`).
  - `mcp_sandbox.rs` — مدير عزل الـ MCP (`McpSandboxManager`): تشغيل كل MCP محلي داخل Sandbox معزول (`Bubblewrap` مع فحص `detect_working_bwrap()`، أو `PosixRlimit` بحد ذاكرة وملفات وبيئة نظيفة `env_clear()`)، والاتصال بـ Remote HTTP/SSE، بالإضافة إلى وضع `MobileBridge` للعمل بسلاسة على أندرويد.
  - `safety.rs` — بوابة الأمان (`SafetyGate`): تصنيف الأوامر والعمليات الخطرة (الحذف، التعديل المدمر، أوامر الشل المتسلسلة) وإيقاف التنفيذ لطلب موافقة المستخدم، مع سقف **3 محاولات إصلاح** كحد أقصى.
  - `secrets.rs` — خزنة الأسرار (`SecretVault`): قائمة مفاتيح مسموح بها فقط (`ALLOWED_SECRET_KEYS`)، حفظ مشفر الصلاحيات (`0600`)، وعدم إرجاع القيم الخام مطلقاً عبر HTTP.
  - `state.rs` — الحالة المحمولة `state.json` للتعافي الفوري بعد الانقطاع أو إعادة التشغيل.
  - `tools.rs` — أدوات ملفات آمنة محصورة داخل `workspace` (تمنع الخروج خارج المجلد `Path Traversal`).
  - `voice.rs` — محرك الصوت ثنائي اللغة: **Microsoft Edge Neural TTS** (صوت مصري `ar-EG-SalmaNeural` / `ar-EG-ShakirNeural` عبر WebSocket مع توقيع `Sec-MS-GEC`) + بديل تلقائي `Gemini TTS`، وتحويل الصوت لنص (STT) عبر `Gemini API` + بديل `Groq Whisper`.
  - `web.rs` — قارئ الويب `Obscura` لتحويل صفحات HTML إلى Markdown نظيف مع حماية ضد هجمات SSRF.
  - `telegram.rs` — بوت تليجرام لإرسال إشعارات إنجاز المهام، طلب موافقات Safety Gate بأزرار تفاعلية، واقتراح المهمة التالية.
- `crates/pezo-cli/src/main.rs` — أداة سطر الأوامر `pezo` (`serve`, `run`, `resume`, `status`, `doctor`, `memory`, `approvals`, `mcp`, `voice`, `web`, `telegram`).

### ب) تطبيق أندرويد (`android/app/`)
- `build.gradle.kts` — إعدادات Gradle (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, `versionCode = 7`, `versionName = "0.6.0"`, `useLegacyPackaging = true`, اختبارات Robolectric).
- `src/main/jniLibs/arm64-v8a/libpezo_core.so` — نواة Rust المجمّعة لـ `aarch64-linux-android` (~7.1 MB).
- `src/main/java/com/pezo/agent/`:
  - `PezoApp.kt` — نقطة تهيئة التطبيق.
  - `api/PezoModels.kt` و`api/PezoApiClient.kt` — نماذج البيانات وعميل HTTP المحلي لكل endpoints النواة.
  - `security/SecureKeyStore.kt` — التخزين المشفر بـ `EncryptedSharedPreferences (AES-256-GCM)` للمفاتيح، الموديل المختار، مستوى التفكير، وضع بيزو، ومعرّف الجلسة النشطة `activeSessionId`.
  - `security/SmartKeyDetector.kt` — كاشف ذكي لنوع المفتاح عند اللصق (`sk-or-` OpenRouter، `sk-ant-` Anthropic، `sk-` OpenAI، `AIza` Gemini، `nvapi-` NVIDIA، `gsk_` Groq، `xai-` xAI) مع روابط مباشرة لصفحة استخراج كل مفتاح.
  - `service/PezoForegroundService.kt` و`service/BootReceiver.kt` — تشغيل نواة Rust في الخلفية وإعادة التشغيل تلقائياً بعد إقلاع الهاتف.
  - `worker/PezoCheckpointWorker.kt` — مهمة `WorkManager` كل 15 دقيقة لحفظ الحالة والتحقق من سلامة النواة.
  - `sync/BrainSyncManager.kt` — مزامنة `pezo_brain.db` و`state.json` بين التطبيق والنواة.
  - `voice/VoiceController.kt` — تسجيل الصوت من الميكروفون وتشغيل صوت القراءة (TTS).
  - `ui/MainActivity.kt` — شاشة الدردشة الرئيسية، القائمة الجانبية (Drawer) لسجل المحادثات والأرشيف، أوضاع بيزو الـ 5، قائمة الموديلات الصاعدة بالنبضة الحية، المرفقات (صور/PDF/ملفات)، زر الميكروفون، وزر الـ MCP السريع.
  - `ui/ChatAdapter.kt` — عرض الرسائل (عربي/إنجليزي)، بطاقة التفكير القابلة للطي (`Thinking...`)، شارات الأدوات، عرض الصور المولّدة (`ivGeneratedImage`)، وزر النسخ والقراءة الصوتية.
  - `ui/ApiKeysSettingsActivity.kt` — شاشة إدارة المفاتيح المشفرة، اللصق الذكي (Smart Paste)، إظهار/إخفاء المفتاح، وزر اختبار الاتصال لكل مزوّد.
  - `ui/McpSettingsActivity.kt`، `ui/McpCatalogAdapter.kt`، `ui/McpDrawerBottomSheet.kt`، `ui/McpIconResolver.kt`، `ui/LogoImageLoader.kt` — متجر الـ MCP داخل التطبيق (المشهور أولاً + بحث فوري في 1,050+ MCP + أيقونات/شعارات الشركات + التفعيل والتثبيت).
  - `ui/NeuralBrainActivity.kt` و`ui/NeuralGraphView.kt` — شاشة الدماغ العصبي التفاعلي (رسم بياني للعقد والمشابك العصبية)، إدارة قواعد التعلم الذاتي، إدارة المهارات (Skills)، وبطاقة **دائرة العمل المستمرة الـ 10 مراحل** مع زر التشغيل المباشر.
  - `ui/ModelPickerBottomSheet.kt`، `ui/PezoMode.kt`، `ui/AttachmentHelper.kt`، `ui/WindowInsetsExt.kt` — منتقي الموديلات ومستوى التفكير، تعريف الأوضاع، قراءة المرفقات، وضبط هوامش أشرطة النظام (`statusBars` / `navigationBars` / `IME`).
- `src/test/java/com/pezo/agent/`:
  - `api/PezoApiClientTest.kt`
  - `security/SmartKeyDetectorTest.kt`
  - `ui/UiVisualQaTest.kt` — اختبارات Robolectric بصرية تولّد 8 لقطات شاشة (LTR + عربي RTL) للتحقق البصري الآلي قبل أي إصدار.

### ج) الفهارس والـ CI/CD
- `registry/mcp_catalog.json` و`docs/registry/mcp_catalog.json` — فهرس الـ 1,050+ MCP بصيغة JSON.
- `.github/workflows/android-release.yml` — خط بناء آلي لـ Rust ARM64 + APK وإصداره على GitHub Releases.
- `.github/workflows/pezo-cloud-failover.yml` — خطة النسخ الاحتياطي/التشغيل السحابي عند انقطاع الجهاز.

---

## 4. تصميم قاعدة البيانات العصبية (`pezo_brain.db`)

تُنشأ تلقائياً داخل `<workspace>/pezo_brain.db` (بمحرك SQLite مدمج `rusqlite` بوضعية `bundled`) وتحتوي على **10 جداول**:

| الجدول | الوظيفة الأساسية |
|---|---|
| `nodes` | عقد الذاكرة العصبية (النوع `kind`، العنوان، المحتوى، الوسوم، درجة الأهمية `importance`، وتاريخ آخر وصول). |
| `synapses` | الروابط العصبية الموزونة (`from_id` → `to_id`، العلاقة `relation`، الوزن `weight`) المستخدمة في خوارزمية **Spreading Activation** (تنتشر عبر 2–3 قفزات لاسترجاع الذكريات المرتبطة تلقائياً). |
| `tasks` | سجل المهام الذاتية (`id`, `goal`, `status`, `plan_json`, `result_summary`, `retry_count`). |
| `checkpoints` | نقاط الحفظ المتسلسلة لكل خطوة في المهمة لاستئناف العمل من آخر نقطة دون تكرار. |
| `approvals` | سجل طلبات الموافقة من بوابة الأمان (`SafetyGate`) للأفعال الخطرة. |
| `chat_sessions` | جلسات الدردشة المستمرة (العنوان التلقائي، التثبيت `pinned`، الأرشفة `archived`، وآخر تعديل). |
| `chat_messages` | رسائل كل جلسة (`role`, `content`, `thinking`, `model`, `attachments_json`, `tools_json`) مرتبطة بـ `session_id` واحد طوال المحادثة. |
| `skills` | المهارات القابلة للتفعيل والتعطيل والتعديل، والتي تُحقن في موجه النظام (System Prompt). |
| `self_learning_rules` | قواعد التعلم الذاتي المستخرجة تلقائياً من كلام المستخدم (مثل: "دايماً رد عليا بالمصري") أو من أخطاء المهام السابقة (`record_error_lesson`). |
| `mcp_catalog` | فهرس الـ 1,050+ MCP مع عمود `popularity` لترتيب المشهور أولاً، حالة `enabled`، التثبيت `pinned`، والبيئة المخصصة. |

---

## 5. منظومة النماذج والنبضة الحية والإصلاح الذاتي (`llm.rs`)

### المزوّدون المدعومون (8 مزوّدين)
1. **OpenRouter** (`OPENROUTER_API_KEY`)
2. **OpenAI** (`OPENAI_API_KEY`)
3. **Anthropic Claude** (`ANTHROPIC_API_KEY`)
4. **Google Gemini** (`GEMINI_API_KEY`)
5. **NVIDIA NIM** (`NVIDIA_API_KEY`)
6. **Groq** (`GROQ_API_KEY`)
7. **xAI Grok** (`XAI_API_KEY`)
8. **Custom OpenAI-Compatible** (`CUSTOM_API_KEY` + `CUSTOM_BASE_URL`)

### القواعد الحرجة المُطبّقة في v0.6.0 (مهم جداً للحفاظ عليها!)
1. **فلتر موديلات الدردشة فقط (`is_chat_capable_model`):** يمنع ظهور أي موديل غير مخصص للمحادثة مثل `gliner2-pii`، `safety-guard`، `embed`، `rerank`، `whisper`، `tts`، `starcoder`، `orpheus`، `parse`.
2. **النبضة الحية الفعلية (`POST /models/pulse`):** لا تكتفي بقراءة `/v1/models` (لأن NVIDIA وGemini قد يعرضان موديلات متوقفة تعيد `404`)؛ بل ترسل طلب فحص حقيقي متوازي (`max_tokens: 12` بمهلة 7 ثوانٍ) وتعرض فقط الموديلات التي استجابت فعلياً مع زمن الاستجابة (`latency_ms`) ومستويات التفكير المتاحة (`Off / Low / Medium / High`) ومؤقت تخزين (`verified_cache`).
3. **الإصلاح الذاتي التلقائي (Self-Healing Fallback):**
   - عند خطأ `400/422` بسبب معاملات التفكير (`reasoning_effort` / `thinking`)، يعيد الطلب تلقائياً بدون معاملات التفكير.
   - عند خطأ `404` (موديل متوقف مثل `gemma-3-12b-it` أو `gemini-2.5-flash`)، يبحث تلقائياً عن أقرب موديل شغال على **نفس المفتاح** ويكمل الرد دون إظهار خطأ للمستخدم.
4. **هيدر `User-Agent` وجذور الشهادات (TLS):**
   - تم ضبط `User-Agent: Pezo-Agent/0.6.0` لتجنب حظر Cloudflare `403 error code: 1010` على **Groq**.
   - تم تفعيل `rustls-tls` و`rustls-tls-native-roots` معاً في `reqwest` لضمان عمل الاتصال على أندرويد ولينكس وخلف أي Proxy.
5. **الموديلات الافتراضية الحية (ديسمبر 2026):**
   - Gemini: `gemini-3.5-flash-lite`
   - NVIDIA NIM: `qwen/qwen4-35b-a3b` (دردشة + تفكير)، `nvidia/nemotron-3-nano-omni-30b-a3b-reasoning` (رؤية Vision)، `nvidia/nemotron-3.5-lightning-30b-a3b`، `nvidia/nemotron-3-ultra-550b-a55b`
   - Groq: `openai/gpt-oss-120b`، `qwen/qwen3.8-27b`، `openai/gpt-oss-20b`، `allam-2-7b`
6. **وعي الوكيل والرؤية وتوليد الصور التلقائي:**
   - تُحقن خلاصة المفاتيح والموديلات النشطة (`capability_summary`) في سياق الوكيل، فيعرف بدقة ما يمتلكه.
   - عند طلب توليد صورة، يستدعي `generate_image()` عبر المفتاح المناسب (OpenAI / Gemini Imagen / xAI / OpenRouter)، ثم يمرّر الصورة الناتجة تلقائياً لموديل **Vision** المتاح لمراجعتها قبل تسليمها للمستخدم.

---

## 6. دائرة العمل المستمرة الذاتية (10-Step Autonomous Loop)

مُنفّذة بالكامل في `crates/pezo-core/src/agent.rs` (بديل نظام Obsidian الورقي بالذاكرة العصبية في Rust):

```mermaid
flowchart LR
    S1["1. الجدولة وتنسيق الوقت"] --> S2["2. استدعاء نواة بيزو"]
    S2 --> S3["3. استدعاء الذاكرة والمهارات وMCP ودروس الأخطاء"]
    S3 --> S4["4. التخطيط والبحث بالويب"]
    S4 --> S5["5. التنفيذ المتسلسل + نقاط الحفظ"]
    S5 --> S6["6. المراجعة الذاتية والإصلاح (حد 3 محاولات + Safety Gate)"]
    S6 --> S7["7. حفظ المخرجات (outputs/task_id.md)"]
    S7 --> S8["8. التعلم الذاتي وتحديث pezo_brain.db"]
    S8 --> S9["9. إشعار المستخدم (التطبيق / Telegram)"]
    S9 --> S10["10. اقتراح المهمة التالية"]
    S10 -.->|"تغذية راجعة مستمرة"| S1
```

- يتم حفظ مخرجات كل مهمة فعلياً في `<workspace>/outputs/task_<short_id>.md`.
- يمكن فحص حالة الدائرة في أي لحظة عبر `GET /api/v1/loop/status` أو من شاشة **Neural Brain** داخل تطبيق أندرويد.

---

## 7. مرجع نقاط الاتصال البرمجية (Local REST API — `127.0.0.1:7420`)

| المجموعة | Endpoint | الوظيفة |
|---|---|---|
| **الصحة والدردشة** | `GET /health` | حالة النواة والإصدار والمزوّدين النشطين |
| | `POST /chat` أو `/api/v1/chat` | إرسال رسالة (يدعم `session_id`, `model`, `thinking_effort`, `mode`, مرفقات صور/PDF/نصوص) |
| **الموديلات والنبضة** | `GET /models` | قائمة الموديلات المتاحة |
| | `GET/POST /models/pulse` | النبضة الحية لفحص الموديلات الشغالة فعلياً وزمن الاستجابة |
| **الجلسات** | `GET/POST /sessions` | عرض أو إنشاء جلسة دردشة جديدة |
| | `PATCH/DELETE /sessions/{id}` | تعديل العنوان / التثبيت / الأرشفة / الحذف |
| | `GET /sessions/{id}/messages` | استرجاع كل رسائل جلسة محددة |
| **المهام والدائرة** | `GET/POST /api/v1/tasks` | عرض المهام أو تشغيل مهمة عبر الدائرة ذات الـ 10 مراحل |
| | `GET /api/v1/tasks/{id}` & `POST .../resume` | متابعة مهمة أو استئنافها من آخر Checkpoint |
| | `GET /api/v1/loop/status` | حالة الدائرة المستمرة وآخر المخرجات المحفوظة |
| | `GET /api/v1/approvals` & `POST .../{id}` | عرض والموافقة/الرفض على طلبات بوابة الأمان |
| **الذاكرة والتعلم** | `GET /memory/graph` | بيانات الرسم البياني العصبي (العقد + المشابك) |
| | `GET/POST /api/v1/memory/nodes` | إضافة أو استعراض عقد الذاكرة |
| | `PATCH/DELETE /memory/nodes/{id}` | تعديل أو حذف عقدة ذاكرة |
| | `GET /api/v1/memory/recall` | الاستدعاء العصبي بـ Spreading Activation |
| | `GET/POST /learning/rules` & `PATCH/DELETE .../{id}` | إدارة قواعد التعلم الذاتي |
| | `GET/POST /skills` & `PATCH/DELETE .../{id}` | إدارة المهارات |
| **متجر وعزل MCP** | `GET /mcp/catalog` | البحث في الـ 1,050+ MCP (مرتبة بالشهرة أولاً) |
| | `POST /mcp/catalog/sync` & `/custom` | تحديث الفهرس أو تسجيل MCP مخصص |
| | `POST /mcp/{id}/toggle` | تشغيل/إطفاء الـ MCP معزولاً (أو عبر MobileBridge) |
| | `PATCH /mcp/{id}/pin` & `/config` | تثبيت في شريط الدردشة أو ضبط متغيرات البيئة |
| | `POST /mcp/{id}/call` | استدعاء أداة داخل MCP نشط |
| **الصوت والويب وتليجرام** | `POST /voice/tts` & `/voice/stt` | تحويل النص لصوت (Edge Neural/Gemini) والصوت لنص (Gemini/Groq) |
| | `POST /web/fetch` | جلب صفحة ويب وتحويلها إلى Markdown نظيف |
| | `POST /telegram/notify` & `/poll` | إرسال إشعار أو استلام موافقات تليجرام |
| **المفاتيح والمزامنة** | `GET/POST /config/keys` | قراءة حالة المفاتيح (Boolean فقط) أو حفظها في `.env` |
| | `POST /config/keys/test` | اختبار اتصال مفتاح مزوّد معيّن |
| | `GET /sync/status` & `GET/POST /sync/bundle` | تصدير/استيراد حزمة المزامنة (`pezo_brain.db` + `state.json`) |

---

## 8. دليل البناء، الاختبار، والترجمة لأندرويد (Build & Release Playbook)

### 1. اختبار نواة Rust محلياً
```bash
cargo test --workspace
cargo run -p pezo-cli -- doctor
```

### 2. بناء نواة Rust لأندرويد ARM64 (`libpezo_core.so`)
يتطلب `Android NDK` وهدف Rust `aarch64-linux-android`:
```bash
rustup target add aarch64-linux-android
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export AR_aarch64_linux_android="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar"

cargo build --release --target aarch64-linux-android -p pezo-cli
cp target/aarch64-linux-android/release/pezo \
   android/app/src/main/jniLibs/arm64-v8a/libpezo_core.so
```

### 3. اختبار وبناء تطبيق أندرويد + الفحص البصري الآلي
```bash
cd android
ANDROID_HOME=/opt/android-sdk gradle --no-daemon testDebugUnitTest assembleDebug
```
- يولّد `UiVisualQaTest.kt` 8 لقطات شاشة (LTR + عربي RTL) للتحقق من عدم وجود أي تداخل مع أشرطة النظام.
- ناتج البناء: `android/app/build/outputs/apk/debug/app-debug.apk` (يحتوي بداخله على `lib/arm64-v8a/libpezo_core.so`).

### 4. نشر APK على فرع `releases` للتحميل المباشر
```bash
git fetch origin +refs/heads/releases:refs/remotes/origin/releases
git worktree add /tmp/pezo-rel origin/releases
cp android/app/build/outputs/apk/debug/app-debug.apk /tmp/pezo-rel/pezo-v0.6.0-arm64-standalone.apk
git -C /tmp/pezo-rel add pezo-v0.6.0-arm64-standalone.apk
git -C /tmp/pezo-rel commit -m "Release Pezo v0.6.0 standalone ARM64 APK"
git -C /tmp/pezo-rel push origin HEAD:releases
git worktree remove --force /tmp/pezo-rel
```

---

## 9. ملاحظات حرجة وأمور يجب الانتباه لها عند استكمال التطوير (Gotchas & Next Roadmap)

### نقاط فنية مهمة جداً لأي مطوّر يكمل العمل:
1. **اختبار `mcp_sandbox` على GitHub Actions Ubuntu 24.04:**
   - في [mcp_sandbox.rs](crates/pezo-core/src/mcp_sandbox.rs)، فحص `detect_working_bwrap()` يختبر `bwrap --ro-bind / / --unshare-pid -- true`. على خوادم GitHub Actions حيث ينجح `bwrap` لكن `python3` أو `script_path` يكون داخل `/tmp` غير مربوط داخل `bwrap`، قد يفشل الاختبار `toggle_on_spawns_isolated_stdio_sandbox_and_toggle_off_kills_it_and_strips_tools` في CI فقط (بينما ينجح محلياً 20/20). **الحل المستقبلي السريع:** ربط المسار الأب للسكربت (أو `/opt`) كـ `--ro-bind` في `spawn_stdio_sandbox` عند تشغيل الاختبارات، أو تخطي `bwrap` حين يكون مسار السكربت خارج `sandbox_dir`.
2. **التوقيع الرسمي للإصدار (Release Signing):**
   - الـ APK المنشور حالياً موقّع بمفتاح debug جاهز للتثبيت المباشر على الهاتف. عند التجهيز لنشر Google Play أو تحديثات فوق نفس التثبيت، يُفضّل إضافة `release.keystore` عبر GitHub Secrets في `.github/workflows/android-release.yml`.
3. **إصدارات Rust وAndroid مرتبطة ببعضها:**
   - أي تعديل في `crates/pezo-core` **لن ينعكس على الهاتف** إلا بعد إعادة ترجمة `aarch64-linux-android` ونسخ الثنائي إلى `android/app/src/main/jniLibs/arm64-v8a/libpezo_core.so` ثم إعادة بناء الـ APK.
4. **ثبات الجلسة وعدم كسرها:**
   - لا تُنشئ جلسة جديدة عند إرسال رسالة عادية؛ استخدم دائماً `SecureKeyStore.getActiveSessionId()` و`ensure_session_with_id` في النواة.
5. **المفاتيح المسموح بها (`ALLOWED_SECRET_KEYS`):**
   - عند إضافة أي مزوّد ذكاء اصطناعي أو خدمة جديدة، يجب تسجيل اسم المفتاح في `ALLOWED_SECRET_KEYS` داخل `crates/pezo-core/src/secrets.rs` أولاً وإلا سيرفضه `SecretVault`.

### مقترحات التطوير القادمة (v0.7.0 وما بعدها)
- **البث المباشر للردود (SSE Streaming):** عرض كلمات الرد والتفكير لحظياً (token-by-token) في شاشة الدردشة.
- **مؤقت جدولة حقيقي داخل النواة (Cron Scheduler):** تنفيذ المرحلة ① من الدائرة المستمرة أوتوماتيكياً بمواعيد محددة وإرسال تقرير يومي على تليجرام.
- **تطبيق سطح مكتب (Desktop UI عبر Tauri/WebView):** يستهلك نفس الـ REST API المحلي `127.0.0.1:7420` بدون تكرار أي منطق.
- **تشغيل MCPs حقيقية عن بُعد بـ OAuth (مثل Canva / GitHub / Google Drive):** إضافة تدفق OAuth مبسّط داخل شاشة إعدادات الـ MCP لربط الحسابات الحقيقية مباشرة.
