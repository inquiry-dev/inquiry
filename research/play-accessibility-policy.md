# Google Play 對無障礙服務與自動化的政策

> 研究票：inquiry-dev/inquiry-planning#3
> 查證日期：2026-12-07。來源只用 Google 一手資料：Play Console 說明中心的政策頁、政策公告，以及 developer.android.com 和 Android Developers Blog。
> 用語依 `GLOSSARY.md`：Host App、Target App、UI Operation、Screen Takeover、Task。

## 結論

**以 LLM 規劃步驟、透過 `AccessibilityService` 代替 User 操作 Target App 的 agent，就是 Google Play 現行政策點名禁止的用途。** 如果 Host App 在 Play 上架，又帶著 SDK 的 UI Operation 模組，審核時就會撞上這條禁令。只有一個例外：Host App 本身是經過驗證的身障輔助工具（`isAccessibilityTool`），而且 agent 功能服務於這個核心目的。

政策原文：Accessibility API「is not designed and cannot be requested for: … an app that autonomously initiates, plans, and executes actions or decisions」。可以使用 API 的自動化只剩一種：「deterministic, rule-based automation, where behavior follows a static, human-defined script」（例：「If Trigger X occurs, perform Action Y」）。LLM 即時規劃出來的操作序列不屬於這種。另外，政策把「automation tools, assistants」明列為**不符合** `isAccessibilityTool` 的 App 類型。[1][2][3]

### 可以上架

- **完全不含 UI Operation 模組**的 Host App。它只用 Harness、Host Tool，以及走 Intent 或公開 API 的 App Integration。這種 App 的合併後 manifest 裡沒有 `AccessibilityService`，Accessibility API 的宣告與審核不會被觸發。[2][9]
- 用無障礙服務執行**確定性、由人事先寫好的腳本**，例如「收到 X 就做 Y」，執行過程沒有 LLM 做規劃或決策。這種用法仍須完成 Play Console 宣告、App 內顯著揭露與同意，並在商店頁面說明用途。[1][2]
- Host App 的**核心功能確實是協助身障者**，例如給肢體障礙者用的語音操控工具。這種 App 可以正當宣告 `isAccessibilityTool=true`，政策也允許「Verified accessibility tools」為核心目的使用自主功能。但必須通過 Play 驗證；「順便幫到部分使用者」的通用助理不算。[2]

### 有風險

- **User 每次手動發起 Task，再由 LLM 規劃並執行 UI Operation。** 政策的措辭是「autonomously initiate, plan, and execute」，有人可能主張「由 User 發起」就不算 autonomously initiate。但 2025-10-30 的公告把範圍說成「any use of this API that enables an app to autonomously initiate, plan, and execute actions」，而唯一明文的豁免只有「static, human-defined script」。LLM 規劃不在豁免範圍內。**Google 沒有公開說明這種情況會怎麼審，本文無法確認，實務上應預設會被拒。**[1][3][4]
- **把 UI Operation 放在可選模組，但 Host App 有引入、只是預設不啟用。** 函式庫 manifest 會合併進 App 的 manifest，所以 Host App 仍然算是「include an AccessibilityService」，必須提交宣告。SDK 政策也禁止「hidden, dormant, or undocumented features」。預設不啟用不會讓 App 免除審核。[2][9][10]
- **App 內 agent 會讀取 Target App 畫面內容並送到雲端模型。** 這要過 User Data 政策：顯著揭露、明確同意、Data safety 表單必須涵蓋 SDK 的資料流。Target App 若有 `FLAG_SECURE` 畫面，Host App 不得繞過。[6][7][11]
- `QUERY_ALL_PACKAGES`：只有「core user-facing functionality … requires broad visibility」才准用，許可清單上沒有 agent 或自動化類 App。應該改用有限、明確的 `<queries>`。[5]
- 前景服務：長時間執行 Task 若使用 FGS，必須是 User 發起或 User 可察覺、User 能停止、只跑到任務完成，並且在 Play Console 宣告類型、附上影片。這可以做到，但要逐一準備。[8][12]

### 一定被拒（或會被下架、停權）

- 非身障輔助用途的 Host App 宣告 `isAccessibilityTool=true`。官方部落格寫明「Play will reject it and Google Play Protect will block it on user devices」。[13]
- 非身障輔助工具用 Accessibility API 驅動「autonomous decision-making agents」，也就是 agent 主動發起、規劃並執行。[1][3]
- 用 Accessibility API 在未經 User 許可下變更設定、阻止 User 停用或解除安裝、繞過 Android 內建的安全或隱私控制，或者以欺騙性方式操作 UI。[1]
- 沒有完成宣告就使用，或宣告不實：「non-declared uses … may result in a suspension of your app」，嚴重時開發者帳號會被終止。[2]

### 對 Inquiry 的含義（推論，非政策原文）

- 核心 SDK 必須**完全不含** `AccessibilityService`。UI Operation 應該做成獨立 artifact，不能是核心的傳遞相依，這樣大多數 Host App 不受這條政策影響。
- 只有這幾種 Host App 適合 UI Operation 模組：真正的身障輔助 App、不經 Play 散布的 App（企業內部、側載），或者只跑確定性腳本的 App。SDK 文件應該直接寫明這個限制。
- Google 已經走出官方路線，但還沒開放給第三方。AppFunctions 讓 Target App 主動暴露功能給 agent；平台級的「UI automation framework」目前只給 Gemini 使用。2026-02 的公告說「plan to share more details later this year」，但截至查證日，本文沒有找到第三方 agent 可以使用的正式管道（未確認）。[14][15]

---

## 細節

### 1. Accessibility API 政策現況

政策本文在「Permissions and APIs that Access Sensitive Information」頁的 Accessibility API 段落：[1]

- **不得用於：**未經許可變更使用者設定，或阻止使用者停用、解除安裝 App；繞過 Android 內建的安全控制、隱私控制與通知；以欺騙性或違反政策的方式變更或利用 UI。
- **「not designed and cannot be requested for」：**遠端通話錄音；「an app that autonomously initiates, plans, and executes actions or decisions」。
- 「The use of the Accessibility API must be documented in the Google Play listing.」
- 「Apps must use more narrowly scoped APIs and permissions in lieu of the Accessibility API when possible.」
- Key considerations 的 Don't 清單也有：「Use the API to autonomously initiate, plan, and execute actions or decisions.」

另一頁「Use of the AccessibilityService API」補充了以下細節：[2]

- 自動化工具「must ensure that all actions performed on a user's behalf are for a narrow and clearly understood purpose」。
- 自主發起、規劃與執行被描述為「strictly prohibited」，例外只有 verified accessibility tool。
- 明文豁免：「does not prohibit deterministic, rule-based automation, where behavior follows a static, human-defined script」，例子是「If Trigger X occurs, perform Action Y」。
- 就算是 verified accessibility tool，也必須遵守 User Data、Malware、Device and Network Abuse、Deceptive Behavior 等其他政策。

**沿革：**

- 2025-10-30 的政策公告首次明文寫入這條規定：「clarify and reinforce our existing rules that any use of this API that enables an app to autonomously initiate, plan, and execute actions is prohibited」。理由是這類用法可能「change user settings without permission」，或「executing actions without the user's knowledge or consent」。[4]
- 2026-10-29 的公告在 Clarifications 裡更新了「isAccessibilityTool flag usage and disclosure requirements based on app designation」的摘要。公告沒有放寬 agent 用途。[3]
- 這兩份公告都沒有出現「AI agent」字樣。不過政策頁的摘要把禁止用途概括為「power autonomous decision-making agents」。[1][16]

### 2. `isAccessibilityTool` 的意義與資格

- API 文件寫：「Attribute indicating whether the accessibility service is used to assist users with disabilities. This criteria might be defined by the installer. The default is false.」[17]
- Play 的資格條件：只有「services that are designed to help people with disabilities access their device」才能宣告。例子有螢幕閱讀器、switch 或語音輸入系統、點字系統，以及認知障礙或多重障礙工具。協助身障者必須是**主要目的**，所以「順便幫到部分肢體障礙者」的通用語音助理不符合。[2]
- 明列**不符合**的 App 類型：「antivirus software, automation tools, assistants, monitoring apps, cleaners, password managers, and launchers」。[2]
- 宣告為工具的 App 可以免除顯著揭露與同意的要求。[2]
- 不符合資格的 App「may not use the flag」，必須改為遵守 User Data 政策的揭露與同意要求。[1]
- 誤用的後果：「Play will reject it and Google Play Protect will block it on user devices」。[13]

**平台的技術限制（與政策無關，但直接影響 UI Operation 能做到什麼）：**

- Android 14（API 34）起，標記了 `accessibilityDataSensitive` 的 view 只對 `isAccessibilityTool="true"` 的服務開放讀取與動作。`filterTouchesWhenObscured="true"` 會隱含啟用這個標記。[18]
- Android 16（API 36）起，同樣的標記也會擋下非工具服務用 `dispatchGesture` 注入的手勢。[18]
- 實際影響：Target App 的登入、交易確認等敏感畫面，非工具服務讀不到也點不了。
- Advanced Protection 模式「Restricts accessibility services to verified accessibility tools」。使用者開啟這個模式後，非工具服務會受到限制；具體行為沒有寫明，本文未確認。[19]

### 3. Play Console 宣告表單與顯著揭露

**宣告的觸發條件**是「apps that target API level 31 and include an AccessibilityService」，從 2021-11-03 起適用。[2]

**非工具 App 的宣告內容：**[2]

- API 用途：App functionality、Analytics、Personalization 等。
- 是否收集或分享個人與敏感資料，以及收集了哪些資料類型。
- 一段影片，內容要有：開啟 App、找到揭露的路徑、同意與不同意兩種流程，以及一項核心功能。
- 服務 XML 裡的 `description` 或 `htmlDescription` 不能取代 App 內揭露。
- 用途改變時必須重新提交宣告。

**工具 App 的宣告內容：**一項使用 API 的核心功能、服務的障礙類型、目標使用者，以及一段影片（開啟 App、啟用服務、使用服務）。[2]

**顯著揭露的要求**（適用於非工具 App；User Data 政策與 AccessibilityService 頁的說法一致）：[2][6]

- 必須在 App 內，不能只放在商店描述、網站、隱私權政策或服務條款裡。
- 必須在一般使用流程中出現，不能藏在選單或設定裡。
- 必須說明透過 API 存取或收集哪些資料、如何使用或分享。
- 必須要求肯定的使用者動作（點同意、勾選）。同意請求前面必須緊接著揭露。
- 必須和其他個資揭露分開。

### 4. 「代替使用者自動操作其他 App」與 AI agent

- **Play 政策：**如第 1 節所述，Accessibility API 不能用來做自主規劃與執行的 agent。[1][2][4]
- **Device and Network Abuse 政策：**
  - 禁止「interfere with, disrupt, damage, or access in an unauthorized manner」其他 App，也禁止「access or use a service or API in a manner that violates its terms of service」。如果 Target App 的服務條款禁止自動化操作，UI Operation 可能另外踩到這條。這是推論，政策沒有點名自動化。[11]
  - 所有 App 都必須尊重其他 App 的 `FLAG_SECURE`，不得「facilitate or create workarounds to bypass」。Accessibility Tool 有豁免，但前提是不把受保護內容傳出、儲存或快取到裝置外。[11]
- **AppFunctions**（2026-10-29 公告為新政策，2027-04-14 生效）：
  - Target App 用 AppFunctions 對 agent 暴露功能時，不得「deceive or manipulate AI agents」，也不得「interfering with other applications」。[3][16][20]
  - 這條規範的是**被 agent 呼叫的一方**，不規範 agent。
- **Payments 政策：**同一份公告新增了「facilitate digital purchases through AI or agentic experiences」的說明。如果 Task 涉及數位內容購買，需要另外查證；本文沒有展開。[3]
- **Google 的官方方向**（2026-02-25，Android Developers Blog）：[14]
  - AppFunctions 讓 App 主動把功能暴露給 agent。
  - 另外，Google 正在開發「a UI automation framework for AI agents and assistants to intelligently execute generic tasks on users' installed apps」。預覽版只在 Gemini 上、只限特定機型與少數 App 類別。
  - 機制包含 User 可以監看進度、隨時接手，以及在敏感操作前提醒。
  - 文中說「plan to share more details later this year on how you can use AppFunctions and UI automation」。第三方能否以自己的 agent 使用這個框架，本文未確認。
- **AppFunctions 的呼叫端限制：**
  - 呼叫其他 App 的 AppFunctions 需要特權權限 `EXECUTE_APP_FUNCTIONS`。官方文件寫：「which Android grants only to authorized system assistants」。
  - App 只能呼叫自己 package 內的 AppFunctions。
  - AppFunctions 目前標示為 Experimental，Android 16 以上才能用。[15]
  - 所以 Host App 目前無法用 AppFunctions 對 Target App 做 App Integration。

### 5. 可選模組、預設不啟用，對審核有沒有幫助？

1. **Host App 有引入模組，但預設不啟用：幫助有限。**
   - Gradle 會把函式庫的 manifest 合併成 App 唯一的 `AndroidManifest.xml`，`<service>` 也一起合併。[9]
   - 所以模組裡宣告的 `AccessibilityService` 會出現在 Host App 的 APK 或 AAB 中，符合「include an AccessibilityService」的觸發條件。[2]
   - 宣告、揭露、影片、商店頁說明一樣都不能少。如果用途是 LLM agent，同樣會碰到禁止條款。
   - SDK Requirements 頁寫明，開發者要為 SDK 的程式碼與行為負責，並且不得有「hidden, dormant, or undocumented features」。[10]
2. **Host App 沒有引入模組：Accessibility 政策不會被觸發。**
   - 合併後的 manifest 裡沒有 `AccessibilityService`，就不符合觸發條件。[2][9]
   - 沒有 `<service>` 宣告，系統也無法綁定服務。官方指南要求服務在 manifest 宣告，並受 `BIND_ACCESSIBILITY_SERVICE` 保護。[21]
   - Play 的自動掃描是否也會檢查 bytecode 裡殘留的 `AccessibilityService` 子類別，官方沒有說明（未確認）。保守做法是讓核心 artifact 完全不含這個類別。
   - 其他政策（User Data、Data safety、FGS 等）仍然照常適用於 SDK 的其餘部分。[6][10]
3. **補充：**
   - 如果某個相依項目帶進了不想要的元件，Developer 可以在 App manifest 用 `tools:node="remove"` 把它移除。[9]
   - 但這只是補救手段。設計上應該讓 Host App 主動選擇加入，而不是事後移除。

### 6. 相關政策

**`QUERY_ALL_PACKAGES`：**[5][1]

- 只在「your app's core user-facing functionality or purpose requires broad visibility into installed apps」時允許使用。
- 許可用途有 device search、防毒、檔案管理、瀏覽器；金融與真錢博弈只能基於安全目的使用。
- 必須提交 Permissions Declaration Form。不合規的 App 可能被移除，不實使用可能導致停權。
- 能用有限的目標查詢做到的事，就不得申請這個權限；查到的 App 清單資料不得出售或分享做廣告或分析。
- Agent 想知道有哪些 Target App 時，應該用 manifest `<queries>` 宣告有限的 package 或 intent，不要申請 `QUERY_ALL_PACKAGES`。

**前景服務（FGS）：**

- Device and Network Abuse 政策要求，FGS 只能用於符合以下全部條件的情況：[11]
  - 對 User 有益且與核心功能相關；
  - 由 User 發起，或 User 能察覺；
  - User 能終止；
  - 被系統中斷或延後會造成負面體驗；
  - 只執行到任務完成為止。
- 目標 Android 14 以上的 App 要在 Play Console 宣告每一種 FGS 類型。每種類型都要提供：功能描述、被延後或中斷時對 User 的影響、示範影片，以及從清單選取或自填的用途。`specialUse` 也會被審查。[8]
- SDK Requirements 頁把「SDK that uses foreground services without an appropriate use case」列為常見違規。[10]
- Policy Deadlines 頁另列：2027-01-27 起，Geofencing 不再是核准的 FGS 用途。[12]

**User Data 與 Data safety：**[6][10]

- 開發者必須確保 App 內的第三方程式碼（包括 SDK）符合政策。
- Data safety 區段必須涵蓋「any SDKs in your app」的資料收集與分享。
- 如果 SDK 預設就會收集個人或敏感資料，Google 要求時，開發者必須在兩週內提出顯著揭露與同意的證據。
- 對 Inquiry 的意思是：Harness 送往雲端模型的畫面內容、Task 內容，都必須由 Host App 在 Data safety 裡如實揭露。SDK 應該提供 Developer 填寫 Data safety 所需的資料清單。

### 7. Play 以外的散布（簡述）

- Android 13 起，有「restricted settings」機制：安裝某些 App 後，部分裝置設定會被限制，官方頁面只點名無障礙設定，需要 User 到 App 資訊手動「Allow restricted settings」。[22]
- 官方說明頁沒有寫明哪些安裝來源會被限制（未確認）。

---

## 來源

1. Permissions and APIs that Access Sensitive Information（Accessibility API、Package Visibility、Location 段落）— https://support.google.com/googleplay/android-developer/answer/16585319
2. Use of the AccessibilityService API — https://support.google.com/googleplay/android-developer/answer/10964491
3. Policy announcement: October 29, 2026 — https://support.google.com/googleplay/android-developer/answer/18100766
4. Policy announcement: October 30, 2025 — https://support.google.com/googleplay/android-developer/answer/16550159
5. Use of the broad package (App) visibility (QUERY_ALL_PACKAGES) permission — https://support.google.com/googleplay/android-developer/answer/10158779
6. User Data — https://support.google.com/googleplay/android-developer/answer/10144311
7. （同 11）FLAG_SECURE 要求見 Device and Network Abuse
8. Understanding Google Play's Foreground Service requirements — https://support.google.com/googleplay/android-developer/answer/13392821
9. Merge multiple manifest files — https://developer.android.com/build/manage-manifests
10. SDK Requirements — https://support.google.com/googleplay/android-developer/answer/13323374
11. Device and Network Abuse — https://support.google.com/googleplay/android-developer/answer/16559646
12. Policy Deadlines — https://support.google.com/googleplay/android-developer/table/12921780
13. Enhancing Android security: Stop malware from snooping on your app data（2025-12-11）— https://android-developers.googleblog.com/2025/12/enhancing-android-security-stop-malware.html
14. The Intelligent OS: Making AI agents more helpful for Android apps（2026-02-25）— https://developer.android.com/blog/posts/the-intelligent-os-making-ai-agents-more-helpful-for-android-apps
15. Overview of AppFunctions — https://developer.android.com/ai/appfunctions
16. Preview: Permissions and APIs that Access Sensitive Information — https://support.google.com/googleplay/android-developer/answer/16909972
17. AccessibilityServiceInfo（`android:isAccessibilityTool`）— https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo#attr_android:isAccessibilityTool
18. Tapjacking（`accessibilityDataSensitive`）— https://developer.android.com/privacy-and-security/risks/tapjacking
19. Improve device security with Advanced Protection for Android — https://support.google.com/android/answer/16339980
20. （同 16、3）AppFunctions API 政策
21. Create your own accessibility service — https://developer.android.com/guide/topics/ui/accessibility/service
22. Learn about restricted settings — https://support.google.com/android/answer/12623953

### 未確認事項

- 「User 手動發起每個 Task、由 LLM 規劃執行」能否被認定為非 autonomous：Google 沒有公開解釋或案例。
- Play 是否會因 bytecode 內有 `AccessibilityService` 子類別（但 manifest 沒有宣告）而要求宣告。
- Google 的平台 UI automation framework 是否、何時開放給第三方 agent App。
- Advanced Protection 對非工具無障礙服務的具體處置方式。
