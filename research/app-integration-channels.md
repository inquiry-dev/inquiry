# App Integration 管道盤點

> Ticket: inquiry-dev/inquiry-planning#4
> 調查日期：2026-12-07（以當日 developer.android.com、AOSP、androidx 發行說明、Google Play 政策頁為準）
> 用語依 `GLOSSARY.md`：Host App（嵌入 SDK 的 App）、Target App（被操作的其他 App）、App Integration（透過 Target App 既有的程式管道操作）、UI Operation（透過無障礙服務操作畫面）、Screen Takeover（UI 操作把 Target App 帶到前景、搶走 User 的畫面）。

## 結論

**一般上架到 Play 的 Host App，今天真正可用的 App Integration 管道只有 Intent（含 deep link）與系統內建的 ContentProvider。這兩種都拿得到的結果很有限。** AppFunctions 是唯一「結構化、有回傳值、為 agent 設計」的管道，但呼叫「別的 App」的 AppFunctions 需要 `EXECUTE_APP_FUNCTIONS`，而且受系統 allowlist 管制。官方 FAQ 明說這個權限「只授予經授權的系統助理」，所以 Host App 目前不能當呼叫方。App Actions 只由 Google Assistant/Gemini 履行；別的 App 的 shortcuts 只有 launcher 或語音互動服務讀得到；Slices 從 Android 15 起已淘汰。

重點：

1. **Intent 覆蓋率最高，回饋卻最少。** `ACTION_SEND`、`ACTION_VIEW` 這類最常用的動作，官方規格寫的是 `Output: nothing`，只有 `ACTION_PICK`、`ACTION_GET_CONTENT`、`ACTION_OPEN_DOCUMENT`、`ACTION_CREATE_DOCUMENT` 等「定義為會回傳結果」的協定才拿得到結果。Intent 一定會開啟 Target App 的 Activity，而且 Host App 本身要在前景（Android 10 起限制背景啟動 Activity）。所以 Intent 本質上是「交給 User 在 Target App 裡完成」，agent 無法確認任務是否真的完成。
2. **ContentProvider 是唯一「不開 UI、可讀寫、有結果」的通用管道**，但實際上只涵蓋系統內建資料（行事曆、聯絡人、媒體等），而且需要 User 授予對應的危險權限。第三方 App 很少對外公開 provider，就算有也是各家私有格式。
3. **AppFunctions 是方向，但不是現在。** Target App 可以宣告函式（Jetpack 1.0.0 已在 2026-11-18 stable），呼叫方卻被鎖在系統 allowlist 後面，目前公開可見的呼叫方只有 Gemini。官方沒有公布支援的 App 數量。AppFunctions 對 Inquiry 的近期價值是：Host App 可以呼叫「自己」宣告的 AppFunctions，形式上可以作為 Host Tool 的宣告格式參考。
4. **探索能力受 package visibility 限制。** Android 11 起，App 預設看不到其他已安裝的 App。Host App 應該在 `<queries>` 用 `<intent>` 宣告它關心的動作（例如 `ACTION_SEND`），而不是申請 `QUERY_ALL_PACKAGES`。Play 對 `QUERY_ALL_PACKAGES` 只列出裝置搜尋、防毒、檔案管理、瀏覽器等用途，沒有提到 AI agent，能否通過審查無法確認。至於「各 App 能做什麼」，除了 intent filter 之外，沒有任何一般 App 可用的公開 API 能列舉。

### 總表

| 管道 | 能做什麼 | 能否拿回結果 | 權限／版本需求（呼叫方＝Host App） | 實際覆蓋率 |
|---|---|---|---|---|
| 隱式／顯式 Intent（`ACTION_VIEW`、`ACTION_SEND`、`ACTION_INSERT`、`ACTION_DIAL` 等） | 開啟 Target App 的某個畫面並帶入資料（分享文字或檔案、開地圖、建立行事曆事件草稿） | **多半不行**：`ACTION_SEND`、`ACTION_VIEW`、`ACTION_EDIT` 的規格是 `Output: nothing`。`startActivityForResult` 只適用於「定義為會回傳結果」的協定 | 全版本可用。呼叫方要在前景（Android 10+ 背景啟動限制）。要用 `queryIntentActivities` 先檢查有沒有接收者時，需要在 `<queries>` 宣告（Android 11+） | **最高**：幾乎所有 App 都有 intent filter，但只有標準動作是可預測的 |
| 回傳結果的 Intent 協定（`ACTION_PICK`、`ACTION_GET_CONTENT`、`ACTION_OPEN_DOCUMENT`、`ACTION_CREATE_DOCUMENT`、`ACTION_INSERT` 的目錄形式） | 讓 User 在 Target App 裡選擇或建立一個項目 | **可以**：回傳 content URI，附帶暫時 URI 權限 | 要有前景 Activity（Activity Result API）。User 必須在 Target App UI 中操作 | 中：限於挑選和建立類流程 |
| Deep link／Android App Links | 直接跳到 Target App 的特定內容頁 | **不行**（本質上是 `ACTION_VIEW`） | 全版本可用。App Links 需要 Android 6+ 加上 Google 服務。未經驗證的連結可能跳出選擇對話框 | 中：每個 App 的 URL 格式各自不同，沒有可以列舉的清單 |
| ContentProvider（系統內建：`CalendarContract`、`ContactsContract`、`MediaStore` 等） | 不開 UI，直接查詢、新增、修改、刪除資料 | **可以**（`Cursor`、新列 URI、影響列數） | 需要 provider 定義的權限，例如 `READ_CALENDAR`/`WRITE_CALENDAR`，屬於危險權限，要 User 授予 | 系統資料：高。第三方 App：低（provider 必須 exported 而且格式私有） |
| AppFunctions（`android.app.appfunctions`＋`androidx.appfunctions`） | 呼叫 Target App 宣告的具型別函式（例如建立待辦、搜尋郵件） | **可以**（`ExecuteAppFunctionResponse`，或 `AppFunctionException`） | 平台 API 需要 Android 16（API 36）以上。呼叫別的 App 需要 `EXECUTE_APP_FUNCTIONS`，並受 runtime allowlist 管制。官方 FAQ 稱這是只授予「經授權的系統助理」的特權權限。**Host App 目前不可行**（只能呼叫自己宣告的函式） | **很低**：官方沒有公布數字。已知只有 Galaxy S26／OneUI 8.5+ 上的 Samsung Gallery，以及 Gemini 在行事曆、筆記、待辦類別上的整合，Google 稱「目前與少數 App 開發者合作」 |
| App Shortcuts（`ShortcutManager`、`shortcuts.xml`） | 啟動 Target App 預先定義的捷徑 | 不行 | 讀取和啟動別的 App 的 shortcuts（`LauncherApps.getShortcuts`、`startShortcut`）需要 `hasShortcutHostPermission()`，也就是只有目前的 launcher 或使用中的語音互動服務 | 對 Host App 而言：**不可用** |
| `shortcuts.xml` capabilities／App Actions（BII） | 讓 Assistant／Gemini 依語意把要求對應到 App 的 Intent | 不行（Assistant 啟動 Intent 或顯示 widget） | 由 Google 在上架時註冊並由 Assistant 履行。沒有讓第三方 App 當呼叫方的 API | 對 Host App 而言：**不可用**（間接作用：capabilities 裡的 `<intent>` 本身仍是一般 Intent） |
| Slices | 在其他 App 中顯示 Target App 的範本化 UI | — | 平台 `Slice`／`SliceManager` 已標記 `@Deprecated`：「Slice framework has been deprecated, it will not receive any updates from VANILLA_ICE_CREAM and forward」。androidx.slice 最後一版是 2021-01-13 的 1.1.0-alpha02 | **已淘汰，不考慮** |
| （延伸）MediaSession 控制 | 控制正在播放的媒體 App（播放、暫停、跳曲） | 可以（`MediaController` 狀態） | `getActiveSessions` 需要 `MEDIA_CONTENT_CONTROL`（系統權限），或者呼叫方是**已啟用的 notification listener** | 高（主流媒體 App 都有 MediaSession） |

## 詳細說明

### 1. Intent

**能做什麼。** Intent 是 Android 最基本的跨 App 管道。Host App 可以送出隱式 Intent（由系統依 intent filter 找接收者），或者送出顯式 Intent（指定 package 和 component）。另外，啟動另一個 App 的 Activity 不需要「看得到」那個 App：官方明說可以用隱式或顯式 Intent 啟動另一個 App 的 Activity，「regardless of whether that app is visible to your app」[package-visibility/automatic]。

**能否拿回結果。** 能否拿回結果取決於該 Intent 動作的「協定」有沒有定義輸出。AOSP `Intent.java` 的 Javadoc 對每個標準動作都寫了 Input／Output [AOSP Intent.java]：

- `ACTION_SEND`：`Output: nothing.`
- `ACTION_VIEW`：`Output: nothing.`
- `ACTION_EDIT`：`Output: nothing.`
- `ACTION_PICK`：`Output: The URI of the item that was picked.`
- `ACTION_GET_CONTENT`：`Output: The URI of the item that was picked.`
- `ACTION_OPEN_DOCUMENT`：輸出為選取項目的 URI。
- `ACTION_CREATE_DOCUMENT`：`Output: The URI of the item that was created.`
- `ACTION_INSERT`（目錄 URI 形式）：`Output: URI of the new data that was created.`

`Activity.startActivityForResult()` 的文件直接寫明限制 [AOSP Activity.java]：

> Note that this method should only be used with Intent protocols that are defined to return a result. In other protocols (such as `ACTION_MAIN` or `ACTION_VIEW`), you may not get the result when you expect. For example, if the activity you are launching uses `FLAG_ACTIVITY_NEW_TASK`, it will not run in your task and thus you will immediately receive a cancel result.

另外，子 Activity 若因故失敗（例如 crash），呼叫方會收到 `RESULT_CANCELED` [Activity reference]。官方建議改用 AndroidX 的 Activity Result API（`registerForActivityResult`），因為等待結果期間呼叫方的 process 可能因記憶體不足被殺掉（相機這類情境「almost certain」），所以 callback 必須在每次 Activity 建立時無條件註冊 [Get a result from an activity]。也就是說，**拿結果的前提是 Host App 有一個 `ComponentActivity`／`Fragment`**，背景服務沒辦法這樣拿結果。

**對 agent 的意義。** 像 `ACTION_SEND` 分享給某個聊天 App，Intent 只負責「打開 Target App 並帶入內容」。User 最後有沒有按下送出、送到哪裡，Host App 都無從得知。這等同於一次「由 User 收尾的 Screen Takeover」。

**背景限制。** 從 Android 10（API 29）起，App 不在前景時啟動 Activity（Background Activity Launch）會被擋。例外包括：App 有可見視窗、User 授予 `SYSTEM_ALERT_WINDOW`、由系統送出的 `PendingIntent`（例如點通知）等。被擋時呼叫方不會收到例外，系統只會在 Logcat 記一筆「Background activity launch blocked!」[Background activity starts]。所以 agent 若在背景執行（例如 Task 由 Developer 程式碼觸發），**無法任意發 Intent 開啟 Target App**。

**Deep link／App Links。** Deep link 透過 Intent 系統路由，會受系統的選擇對話框影響。Android App Links 驗證網域後可以直接開啟對應 App，支援 Android 6 以上而且需要 Google 服務；Android 15 加入 Dynamic App Links [App Links]。Deep link 本質上是 `ACTION_VIEW`，所以同樣**拿不到結果**。另外，每個 App 的 URL 格式各自不同，也沒有可列舉的清單（官方文件沒有提供「列出某 App 支援的 deep link」的 API。這一點是從缺少 API 推論出來的，沒有找到官方明文）。

### 2. AppFunctions

**是什麼。** AppFunctions 是 Android 平台 API 加上 Jetpack 函式庫，讓 App「behave like on-device MCP servers」，把功能公開成 agent 可以發現、可以執行的 tools。它需要 Android 16 以上 [AppFunctions overview]。平台套件文件把它定位成「for system-privileged agents to discover and execute this functionality」，並說明它「is currently a beta/experimental preview feature」[android.app.appfunctions package]。

**Target App 怎麼公開函式。**

- 推薦做法是用 Jetpack：在繼承 `AppFunctionService` 並標註 `@AppFunctionServiceEntryPoint` 的類別裡，用 `@AppFunctionDeclaration(isDescribedByKDoc = true)` 標註 suspend 函式。資料型別用 `@AppFunctionSerializable`。KSP 編譯器會產生 XML schema 供 OS 建立索引 [AppFunctions overview]。
- 平台層的做法：在 XML asset 宣告函式的 metadata，並以兩種方式之一實作。一種是宣告 `AppFunctionService`，manifest 要求 `BIND_APP_FUNCTION_SERVICE`（signature 等級，「only the system can bind to it」）。另一種是 Android 17（`CINNAMON_BUN`＝API 37）起，在 runtime 用 `AppFunctionManager.registerAppFunction` 註冊，可以綁定 Activity scope [android.app.appfunctions package; Manifest.permission; Build.VERSION_CODES]。
- Android 17 起，`AppFunctionService.onExecuteFunction` 收到的 `callingPackage` 一律是空字串，函式不應依呼叫方而改變行為 [android.app.appfunctions package]。
- Jetpack 版本：`androidx.appfunctions` 1.0.0 stable 於 2026-11-18 發布，1.1.0-alpha01 於 2026-12-02 發布 [androidx appfunctions releases]。

**結果。** `executeAppFunction` 的 callback 會回傳 `ExecuteAppFunctionResponse` 或 `AppFunctionException`，函式的回傳值是具型別的物件。這是本次盤點中唯一「為 agent 設計、結構化、有回傳」的管道 [AppFunctionManager]。

**呼叫方需要的權限，以及一般第三方 App 能不能當呼叫方。**

- `AppFunctionManager.executeAppFunction`：「Applications can execute functions they define. To execute functions defined in another component, the caller must have the `Manifest.permission.EXECUTE_APP_FUNCTIONS` or `android.permission.EXECUTE_APP_FUNCTIONS_SYSTEM` permissions.」[AppFunctionManager]
- `searchAppFunctions`：搜尋自己的函式不需要權限。搜尋其他 package 的函式需要 `EXECUTE_APP_FUNCTIONS`，而且必須能透過 `PackageManager.canPackageQuery` 看見對方。API 37 起也可以用 `EXECUTE_APP_FUNCTIONS_SYSTEM` 或 `DISCOVER_APP_FUNCTIONS` [AppFunctionManager]。換句話說，AppFunctions 的發現也受 package visibility 約束。
- `EXECUTE_APP_FUNCTIONS` 在 `Manifest.permission` 參考頁上標示為 **Protection level: normal**，但附註「allowlist checks for AppFunctions API access are enforced at runtime. Depending on the metadata in the allowlist, further requirements may apply.」[Manifest.permission]
- AppFunctions 概覽頁的 FAQ 寫：「Discovering and calling other apps' AppFunctions requires the privileged `EXECUTE_APP_FUNCTIONS` permission, which Android grants only to authorized system assistants.」[AppFunctions overview]
- AOSP 公開的 `main` 分支 `core/res/AndroidManifest.xml` 仍把 `EXECUTE_APP_FUNCTIONS` 寫成 `internal|role`，「currently only granted to preinstalled / system apps having the ASSISTANT role」，另外還有 `EXECUTE_APP_FUNCTIONS_TRUSTED`（`internal|role`，給 `SYSTEM_UI_INTELLIGENCE` role）[AOSP AndroidManifest.xml]。不過同一分支的 `Build.java` 仍把 `BAKLAVA`（API 36）標為 `CUR_DEVELOPMENT`，可見公開的 AOSP `main` 落後於實際出貨版本，**這段只能當歷史參考**。
- **判讀**：三份一手來源對保護等級的寫法不一致（normal＋allowlist、privileged、internal|role），結論卻一致：**未被列入 allowlist 的一般 App 不能呼叫其他 App 的 AppFunctions**。至於 allowlist 的申請管道，官方唯一公開的路徑是 Gemini 的 Connected Apps Platform developer preview。那是讓 **Target App** 開放給 Gemini 呼叫的流程，不是讓第三方 agent 成為呼叫方 [AppFunctions overview]。**沒有找到任何讓第三方 agent App 取得呼叫資格的公開流程（未確認是否存在）**。
- 使用者控制：`PROPERTY_SUPPORT_APP_FUNCTION_USER_CONTROL` 文件提到系統會在安裝時授予呼叫方「always allow」存取（App 沒有遷移到 runtime user control 時），User 可以在系統設定中限制或封鎖 [AppFunctionManager]。可見呼叫方的存取權是以「呼叫方 × Target App」為單位、由 User 管理。

**目前多少 App 支援。** 官方**沒有公布數字**（未確認）。可以找到的一手描述只有 2026-02-25 的 Android Developers Blog：

- 「This integration is currently available on the Galaxy S26 series」，並將擴展到 OneUI 8.5 以上的 Samsung 裝置。範例是 Samsung Gallery 與 Gemini 的整合。
- 「Gemini can already automate tasks across app categories like」Calendar、Notes、Tasks，涵蓋多家製造商的裝置。
- 「We are currently building experiences with a small set of app developers」。
- 同一篇也宣布了另一套「UI automation framework」，讓 agent 不需要 App 整合就能執行任務：先在 Galaxy S26 與部分 Pixel 10 上以 Gemini beta 推出，範圍限於外送、雜貨、叫車類的精選 App [Android Developers Blog 2026-02]。這屬於 UI Operation，不在本票範圍內，但代表 Google 自家 agent 也同時倚賴兩條路。

**對 Inquiry 的可用面。** Host App「can call AppFunctions declared inside its own package」[AppFunctions overview]。這不能用來操作 Target App，但 Developer 可以考慮用 AppFunctions 的宣告方式描述 Host Tool，之後若平台開放第三方呼叫方，同一份宣告也能被其他 agent 使用（這是推論，不是官方建議）。

### 3. 其他管道

**ContentProvider。**

- 透過 `ContentResolver` 對 provider 做查詢、新增、修改、刪除，結果是 `Cursor`、新列的 URI 或影響列數 [Content provider basics]。
- 存取需要 provider 定義的權限。若 provider 沒有定義權限而且沒有 export，其他 App 就無法存取 [Content provider basics]。
- 系統內建 provider 是主要價值所在。例如 Calendar Provider：一般讀寫需要權限；但它也提供 Intent（插入、檢視、編輯事件），把 User 帶到行事曆 App 完成操作，這樣呼叫方就不需要權限 [Calendar provider]。
- 沒有權限時有兩種替代做法：一是用 `ACTION_PICK` 等 Intent 取得「暫時 URI 權限」（`FLAG_GRANT_READ_URI_PERMISSION`），二是把工作交給有權限的 App 在它的 UI 中完成 [Content provider basics]。
- 第三方 App 的 provider 必須明確 export 而且格式各自私有，實務上很少見（這是推論，沒有統計數據）。

**App Shortcuts／`shortcuts.xml` capabilities。**

- 讀取和啟動其他 App 的 shortcuts 要透過 `LauncherApps.getShortcuts`／`startShortcut`，兩者都要求 `hasShortcutHostPermission()`。這個權限「currently available to: The current launcher ... The currently active voice interaction service」[LauncherApps]。一般 Host App 不是 launcher 也不是語音互動服務，所以**無法使用**。
- `shortcuts.xml` 中的 `<capability>` 宣告「the types of actions users can take to launch your app」，每個 capability 對應一個 `intent` [Adding capabilities]。

**App Actions（Google）。**

- App Actions 用 built-in intents（BII），由開發者在 `shortcuts.xml` 以 `<capability>` 宣告。「When you upload your app using the Google Play console, Google registers the capabilities」，再由 Assistant 進行語意比對並啟動 App 的 Intent。另外，「Google may exercise discretion in surfacing your Action」[App Actions overview]。
- 呼叫方只有 Google Assistant（開發者頁面在部分子頁面改稱「Gemini or Google Assistant」），**沒有讓第三方 App 當呼叫方的 API**。
- 履行結果是「launching your app ... or displaying an Android widget」，**沒有結構化回傳** [App Actions overview]。
- 技術上 Host App 也許能讀取 Target App 資源檔裡的 `shortcuts.xml` 來推斷可用的 Intent，但這不是公開 API 支援的用法，**未確認可行性與政策風險**。

**Slices。** 平台的 `android.app.slice.Slice` 與 `SliceManager` 已標記 `@Deprecated`：「Slice framework has been deprecated, it will not receive any updates from VANILLA_ICE_CREAM and forward. If you are looking for a framework that sends displayable data from one app to another, consider using AppSearchManager.」[AOSP SliceManager.java / Slice.java]。Jetpack `androidx.slice` 最後一版是 2021-01-13 的 1.1.0-alpha02，從未出過 stable [androidx slice releases]。**判定：已淘汰。**

**（延伸）MediaSession 與通知。** 這兩個管道不在票面列舉內，但也是「Target App 既有的程式管道」：

- `MediaSessionManager.getActiveSessions` 需要 `MEDIA_CONTENT_CONTROL`。另一個做法是「if your app is an enabled notification listener」，此時傳入自己的 listener component 即可 [AOSP MediaSessionManager.java]。拿到 `MediaController` 後可以控制、讀取主流媒體 App 的播放狀態。
- notification listener 需要宣告 `BIND_NOTIFICATION_LISTENER_SERVICE` 服務，並由 User 在系統的通知存取設定中啟用（`Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`）[AOSP NotificationListenerService.java; AOSP Settings.java]。
- 透過通知的 action 或 RemoteInput 回覆訊息屬於同一條路線，本次沒有深入查證。

### 4. 探索能力：agent 怎麼知道手機上有哪些 App、各自能做什麼

**Package visibility（Android 11+）。**

- 「When an app targets Android 11 (API level 30) or higher and queries for information about the other apps that are installed on a device, the system filters this information by default.」這會影響 `queryIntentActivities()`、`getPackageInfo()`、`getInstalledApplications()`，也會影響啟動其他 App 的 service 等明確互動 [Package visibility]。
- 自動可見的 App 包括：自己、部分系統 package、安裝自己的 App、用 `startActivityForResult` 啟動自己的 App、綁定或存取自己 service／provider 的 App 等 [package-visibility/automatic]。
- 擴大可見範圍的做法是在 `<queries>` 宣告（package、intent、provider）。只有在罕見情況下才使用 `QUERY_ALL_PACKAGES`（protection level normal），而它在 Google Play 上「subject to approval」[Package visibility; Manifest.permission]。
- Google Play 將已安裝 App 清單視為「personal and sensitive user data」[Package visibility]。

**`QUERY_ALL_PACKAGES` 的 Play 政策。**

- 允許的用途是「device search, antivirus apps, file managers, and browsers」，而且必須是核心功能。另有賭博（地理圍欄）與受金融監管交易（僅限安全目的）兩個例外 [Play QUERY_ALL_PACKAGES policy]。
- 「When the required task can be done with a less broad app-visibility method」屬於無效用途 [Play QUERY_ALL_PACKAGES policy]。
- 政策頁**沒有提到 AI 助理或 agent**。嵌入 SDK 的 Host App 能否以此為由申請，**未確認**，而且 Inquiry 的 Host App 多半不是以 agent 為核心功能，勝算偏低（推論）。

**實務上的探索方式（建議）。**

1. 在 SDK 提供的 manifest 片段中，以 `<queries><intent>` 宣告 agent 會用到的標準動作（`SEND`、`VIEW` 加上常見 scheme、`INSERT`／`EDIT` 加上行事曆和聯絡人 MIME、`PICK`、`GET_CONTENT`、`DIAL`、`SENDTO` 等）。這樣就能用 `queryIntentActivities` 列出「能處理這個動作的 App」，同時不碰 `QUERY_ALL_PACKAGES`。
2. 「各 App 能做什麼」只能從 intent filter 推得；shortcuts、App Actions capabilities、AppFunctions metadata 對一般 App 都不可讀（見上文）。所以 agent 的能力目錄只能是「標準動作 × 可處理的 App」，加上 Developer 手動登錄的已知 deep link 格式。
3. AppFunctions 的 `searchAppFunctions` 是官方唯一的「能力目錄」API，但呼叫方必須持有 `EXECUTE_APP_FUNCTIONS`（見第 2 節）。

## 未確認事項

- 實際出貨的 Android 16／17 上，`EXECUTE_APP_FUNCTIONS` 的 allowlist 內容與申請方式，以及第三方 agent App 是否有任何途徑被列入。
- AppFunctions 的實際採用數（官方沒有公布）。
- 以 agent 為由申請 `QUERY_ALL_PACKAGES` 能否通過 Play 審查。
- 讀取其他 App 資源中 `shortcuts.xml` 的可行性與政策風險。
- 第三方 App 公開 ContentProvider 的普及程度（沒有統計數據）。

## 來源

- [AppFunctions overview] https://developer.android.com/ai/appfunctions
- [androidx appfunctions releases] https://developer.android.com/jetpack/androidx/releases/appfunctions
- [android.app.appfunctions package] https://developer.android.com/reference/android/app/appfunctions/package-summary
- [AppFunctionManager] https://developer.android.com/reference/android/app/appfunctions/AppFunctionManager
- [Manifest.permission] https://developer.android.com/reference/android/Manifest.permission （`EXECUTE_APP_FUNCTIONS`、`BIND_APP_FUNCTION_SERVICE`、`QUERY_ALL_PACKAGES`）
- [Build.VERSION_CODES] https://developer.android.com/reference/android/os/Build.VERSION_CODES （`CINNAMON_BUN` = 37、`BAKLAVA` = 36）
- [AOSP AndroidManifest.xml] https://android.googlesource.com/platform/frameworks/base/+/main/core/res/AndroidManifest.xml
- [Android Developers Blog 2026-02] https://android-developers.googleblog.com/2026/02/the-intelligent-os-making-ai-agents.html
- [AOSP Intent.java] https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/content/Intent.java
- [AOSP Activity.java] https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/app/Activity.java
- [Activity reference] https://developer.android.com/reference/android/app/Activity
- [Get a result from an activity] https://developer.android.com/training/basics/intents/result
- [Background activity starts] https://developer.android.com/guide/components/activities/background-starts
- [App Links] https://developer.android.com/training/app-links
- [Content provider basics] https://developer.android.com/guide/topics/providers/content-provider-basics
- [Calendar provider] https://developer.android.com/identity/providers/calendar-provider
- [LauncherApps] https://developer.android.com/reference/android/content/pm/LauncherApps
- [Adding capabilities] https://developer.android.com/develop/ui/views/launch/shortcuts/adding-capabilities
- [App Actions overview] https://developer.android.com/develop/devices/assistant/overview
- [AOSP SliceManager.java / Slice.java] https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/app/slice/SliceManager.java ，https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/app/slice/Slice.java
- [androidx slice releases] https://developer.android.com/jetpack/androidx/releases/slice
- [AOSP MediaSessionManager.java] https://android.googlesource.com/platform/frameworks/base/+/main/media/java/android/media/session/MediaSessionManager.java
- [AOSP NotificationListenerService.java] https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/service/notification/NotificationListenerService.java
- [AOSP Settings.java] https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/provider/Settings.java
- [Package visibility] https://developer.android.com/training/package-visibility
- [package-visibility/automatic] https://developer.android.com/training/package-visibility/automatic
- [Play QUERY_ALL_PACKAGES policy] https://support.google.com/googleplay/android-developer/answer/10158779
