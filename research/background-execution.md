# Task 在背景長時間執行的系統限制

研究日期：2026-12-07。對應票：inquiry-dev/inquiry-planning#6。

範圍：Host App 退到背景後（使用者切走，或 agent 自己切去操作 Target App），Harness 如何讓 Task 繼續執行；Android 12–17 的限制；合規載體；Task 可能被中斷的情況。

所有主張都附來源 URL；未能從一手來源確認者標為「未確認」。dontkillmyapp.com 只當廠牌行為的指標，並明確標示為社群網站。

## 結論

**建議載體：Host App 自己的 foreground service（FGS），由使用者可見的 Activity（或其他列入豁免的使用者動作）啟動，宣告 `specialUse` 類型；Task 狀態每一步落盤（checkpoint），行程被殺後以通知讓使用者一鍵續跑。**

重點如下。

1. **FGS 是唯一同時符合「長時間」「可由 Harness 控制」「Play 可上架」的載體。**
   - `dataSync` 對 target 35+ 有「每 24 小時共 6 小時」的上限，逾時 `onTimeout()` 後幾秒內沒 `stopSelf()` 會 crash；而且 Play 政策只對 Play Asset Delivery 豁免 `dataSync` 的審查準則。
   - `shortService` 約 3 分鐘，不適用。
   - `specialUse` 在 Android 文件中沒有列出時間上限（文件只對 `dataSync`、`mediaProcessing`、`shortService` 列上限；這是依文件列舉範圍的推論，非明文保證），但必須在 manifest 寫 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 並在 Play Console 宣告用途、被中斷的使用者影響與操作影片，並受審查。**Play 是否會核准「agent 執行」這個用途：未確認**，Developer 上架前必須實際送審才知道。
2. **啟動時機是最關鍵的限制。** target 12+ 的 App 不能在背景啟動 FGS（`ForegroundServiceStartNotAllowedException`），除非符合豁免清單。Task 由 User 在 Host App UI 啟動時 App 可見，沒問題；Task 由 Developer 的程式碼在背景觸發（排程、WorkManager）時，只有 FCM 高優先訊息、使用者點通知／widget／bubble、使用者要求的 exact alarm、使用者關閉電池最佳化等少數情形可啟動。
3. **「agent 自己切去操作 Target App」(Screen Takeover) 受背景啟動 Activity 限制。** Host App 若不可見，無法自行 `startActivity` 開啟 Target App，除非持有 `SYSTEM_ALERT_WINDOW`、從通知的 `PendingIntent` 啟動等。因此要在 Task 開始、Host App 仍可見時就完成需要的跳轉，或把需要跳轉的步驟設計成由使用者點通知觸發。
4. **AccessibilityService 不應當作載體。** 它的生命週期由系統管理、只能由使用者在設定中開啟；AOSP 以 `BIND_FOREGROUND_SERVICE_WHILE_AWAKE` 等旗標綁定它。但依 #3 的結論，Play 政策不允許自主 LLM agent 使用，因此 Play 發行的 Host App 不能假設它存在。
5. **WorkManager／JobScheduler／UIDT 只適合當輔助，不適合當主載體。**
   - 一般 job 受 App Standby Bucket 配額與 Doze 延後限制（例如 rare bucket 24 小時內共 10 分鐘）。
   - Android 16 起，與 FGS 同時執行的 job 也受配額限制，WorkManager 的 long-running worker 也可能耗盡配額。
   - UIDT job 是為「使用者啟動的資料傳輸」設計，免 bucket 配額，但 Agent loop 不是資料傳輸；用途是否被 Play 接受：未確認。
   - 合適用法：WorkManager 做「行程被殺後的待辦偵測／重新提醒」，不是跑 loop。
6. **行程可能在任何時候被殺**；偵測用 `ApplicationExitInfo`（API 30+），恢復靠 Task 狀態落盤。使用者在 Task Manager 按 Stop 時整個行程被移除且不給任何 callback。

Task 可能被中斷的情況見〈中斷情況清單〉。

## 1. 前景服務規定（Android 12–17）

### 1.1 版本沿革

| 版本 | 變更 | 來源 |
|---|---|---|
| Android 9 (API 28) | 需 `FOREGROUND_SERVICE` 權限，否則 `SecurityException` | https://developer.android.com/develop/background-work/services/fgs/changes |
| Android 12 (API 31) | target 12+ 的 App 不可從背景啟動 FGS（有例外） | 同上 |
| Android 13 | 使用者可從通知抽屜的 Task Manager（Active apps）按 Stop 停止有 FGS 的 App | https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping |
| Android 14 (API 34) | target 34+ 必須宣告 FGS 類型與對應權限；新增 `health`、`remoteMessaging`、`shortService`、`specialUse`、`systemExempted`；`ongoing` 通知可被使用者滑掉 | https://developer.android.com/about/versions/14/changes/fgs-types-required ；https://developer.android.com/about/versions/14/behavior-changes-all |
| Android 15 (API 35) | `dataSync`、`mediaProcessing`（新）有 6 小時／24 小時上限；`BOOT_COMPLETED` receiver 不得啟動特定類型 FGS；`SYSTEM_ALERT_WINDOW` 的啟動豁免縮窄為「須有可見 overlay 視窗」 | https://developer.android.com/develop/background-work/services/fgs/changes |
| Android 16 (API 36) | 與 FGS 同時執行的 job 受 job 配額限制（不論 target） | https://developer.android.com/develop/background-work/services/fgs/changes |
| Android 17 (API 37) | 新增 App 記憶體上限，超限以 `REASON_MEMORY_LIMITER`(17) 記錄；本次讀的 behavior-changes-all 頁面未見其他 FGS 變更，但該頁自述只列「較重要」的變更，完整 release notes 未讀：**其餘未確認** | https://developer.android.com/about/versions/17/behavior-changes-all |

### 1.2 啟動限制與豁免（Android 12+）

App 在背景時啟動 FGS 會拋 `ForegroundServiceStartNotAllowedException`，除非符合下列情形之一（節錄與 agent 相關者；完整清單見來源）：

- 從使用者可見狀態（如 Activity）轉入。
- 可從背景啟動 Activity。
- 收到 FCM **高優先**訊息（系統可能降級，降級後不能啟動）。
- 使用者對與 App 相關的 UI 元件（bubble、通知、widget、Activity）操作。
- 為完成使用者要求的動作而觸發 exact alarm。
- App 是目前的輸入法。
- 收到 geofence／activity recognition transition 事件。
- 裝置重開後收到 `ACTION_BOOT_COMPLETED`、`ACTION_LOCKED_BOOT_COMPLETED`、`ACTION_MY_PACKAGE_REPLACED`（target 15+ 對特定類型有限制）。
- 使用者關閉該 App 的電池最佳化。
- 持有 `SYSTEM_ALERT_WINDOW`（target 15+ 須同時有可見 overlay）。
- Device owner／profile owner、Companion Device Manager 宣告特定權限。

來源：https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start

另有「while-in-use 權限」限制：`camera`、`microphone`、`location`（及用 `BODY_SENSORS` 的 `health`）類型的 FGS，在 target 14+ 時不能於背景建立，否則 `SecurityException`。同一來源。這對 `specialUse` 不適用（`specialUse` 無執行期權限前置條件），見 1.3。

### 1.3 Android 14+ 的類型選擇

來源：https://developer.android.com/develop/background-work/services/fgs/service-types （另見 https://developer.android.com/about/versions/14/changes/fgs-types-required ）

| 類型 | 前置條件／限制 | 對 agent 的適用性 |
|---|---|---|
| `specialUse` | 權限 `FOREGROUND_SERVICE_SPECIAL_USE`；無執行期權限前置條件；manifest 須以 `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" ...>` 說明用途，提交 Play Console 時審查；文件定義為「其他類型涵蓋不到的有效 FGS 用途」 | **建議**。文件未列時間上限（推論，見結論 1） |
| `dataSync` | 權限 `FOREGROUND_SERVICE_DATA_SYNC`；描述為資料上下傳、備份還原、匯入匯出、fetch data、本機檔案處理、與雲端傳資料 | 語意勉強可涵蓋「呼叫雲端 LLM」，但有 6 小時上限（見 1.4），且 Play 準則對其不寬鬆（見 1.5）。不建議當主要類型 |
| `shortService` | 不需類型權限；約 3 分鐘；不支援 sticky；不能啟動其他 FGS；逾時未停止會 ANR，即使有其他 FGS 也一樣 | 只適合「收尾、不可中斷的短工作」，如把 checkpoint 寫完 |
| `mediaProjection` | 須先呼叫 `createScreenCaptureIntent()` 取得使用者同意 | 只在 Harness 需要擷取螢幕畫面時才相關；是否有授權後的時間／次數限制：本次未查，未確認 |
| `systemExempted` | 僅限 device owner、device admin、VPN 等；否則 `ForegroundServiceTypeNotAllowedException` | 不可用 |
| `connectedDevice`、`health`、`location`、`camera`、`microphone`、`mediaPlayback`、`phoneCall`、`remoteMessaging` | 各有特定前置條件 | 與 agent 用途無關，不應為了躲限制而硬套（Play 會審；見 1.5） |

`startForeground()` 沒有宣告類型、或缺少對應權限，會拋 `MissingForegroundServiceTypeException`／`SecurityException`。來源：https://developer.android.com/about/versions/14/changes/fgs-types-required

### 1.4 逾時行為（Android 15+，target 35+）

來源：https://developer.android.com/develop/background-work/services/fgs/timeout

- `dataSync` 與 `mediaProcessing` 合計每 24 小時最多 6 小時，且兩類型各自計算。
- 到時系統呼叫 `Service.onTimeout(int, int)`，服務須在數秒內 `stopSelf()`，否則拋 `RemoteServiceException`（App crash）。
- 計時器在使用者把 App 帶到前景時重置。
- 6 小時用完後，在使用者把 App 帶回前景前，再啟動 `dataSync` FGS 會拋 `ForegroundServiceStartNotAllowedException`。
- `shortService` 另有更嚴的限制（約 3 分鐘，見上）。
- Android 14 以下沒有 `onTimeout` callback；`mediaProcessing` 在 Android 14 以下逾時時系統會直接把 App 變成 cached（來源：service-types 頁）。

### 1.5 Google Play 要求

- Play 的 Device and Network Abuse 政策規定，FGS 的用途必須：對使用者有益且與核心功能相關；由使用者發起或使用者可感知；可由使用者終止；不能被系統中斷或延後而不造成不良體驗；只在完成任務所需的時間內執行。`systemExempted`、`shortService` 豁免這些準則；`dataSync` 僅在使用 Play Asset Delivery 時豁免。來源：https://support.google.com/googleplay/android-developer/answer/9888379
- target 14+ 須在 Play Console「App content」宣告每個 FGS 類型：功能描述、任務被系統延後或中斷時的使用者影響、示範觸發步驟的影片、從預設清單選用例（清單非窮盡）。所有 FGS 類型都受審查；`specialUse` 僅限「limited scenarios」。來源：https://support.google.com/googleplay/android-developer/answer/13392821
- 對 Inquiry 的含意：Task 若由 User 發起、通知上有「停止」按鈕，符合「使用者發起／可感知／可終止」；由 Developer 程式碼在使用者不知情下自動觸發的 Task，是否被視為「使用者可感知」取決於通知與審查，**未確認**。

### 1.6 使用者停止

Android 13+ Task Manager 按 Stop 時：整個 App 從記憶體移除（不只 FGS）、Activity back stack 清除、FGS 通知移除、App 留在歷史、已排程的 job 與 alarm 仍會在排定時間執行；系統**不給任何 callback**，建議下次啟動時檢查 `ApplicationExitInfo.REASON_USER_REQUESTED`。來源：https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping

## 2. AccessibilityService 能否當載體

- 生命週期完全由系統管理，只能由使用者在設定中開啟；停止於使用者關閉或自己呼叫 `disableSelf()`；系統綁定後呼叫 `onServiceConnected()`。來源：https://developer.android.com/reference/android/accessibilityservice/AccessibilityService
- AOSP 以 `BIND_AUTO_CREATE | BIND_FOREGROUND_SERVICE_WHILE_AWAKE | BIND_ALLOW_BACKGROUND_ACTIVITY_STARTS | BIND_INCLUDE_CAPABILITIES` 綁定（`AccessibilityServiceConnection.bindLocked()`）。來源：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/accessibility/java/com/android/server/accessibility/AccessibilityServiceConnection.java
- 解讀（推論）：這些綁定旗標讓承載行程在裝置清醒時獲得接近前景服務的優先度，並允許從背景啟動 Activity。它不是 FGS，因此文件中的 FGS 類型與 `dataSync` 逾時規則不直接適用，也沒有強制的常駐通知。
- 本次沒有從一手來源確認：force stop／crash 後系統是否自動停用該服務、被殺後是否自動重綁。
- **但**依 #3（https://github.com/inquiry-dev/inquiry-planning/issues/3），Play 政策禁止自主 LLM agent 使用 AccessibilityService，所以 Play 發行的 Host App 不能把它當執行載體，也不能假設使用者已啟用它。
- 與 FGS 的關係：兩者獨立。即使某 Host App 被允許（如側載、企業部署）使用 AccessibilityService，建議仍以 FGS 承載 Harness，讓使用者看得到通知並能停止。這一點是設計建議，非來源明文。

## 3. WorkManager、JobScheduler、UIDT

| 機制 | 能力與限制 | 對 Task 的適用性 | 來源 |
|---|---|---|---|
| WorkManager 一般 worker | 底層用 JobScheduler，受 bucket 配額與 Doze 延後；跨行程重啟與重開機持久化 | 適合「重新提醒／排程」，不適合持續 loop | https://developer.android.com/develop/background-work/background-tasks/persistent ；https://developer.android.com/topic/performance/power/power-details |
| WorkManager expedited | 用於對使用者重要、數分鐘內完成的工作；有 bucket 配額（Active 24 小時 30 分鐘、rare 10 分鐘…） | 不適合長 Task | 同上 |
| WorkManager long-running（`setForeground`） | 可超過 10 分鐘；底層由 WorkManager 代管 FGS；target 14+ 須指定 FGS 類型；Android 16 起可能耗盡 job 配額，文件建議改為直接啟動 FGS | 與直接用 FGS 相比沒有優勢，還多一層配額風險 | https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running |
| JobScheduler 一般 job | Doze 時不執行；bucket 配額（Active 20 分鐘／60 分鐘…Restricted 每天一次最多 10 分鐘） | 不適合 | https://developer.android.com/training/monitoring-device-state/doze-standby ；https://developer.android.com/topic/performance/power/power-details |
| UIDT job（Android 14+） | 為「使用者發起、長時間資料傳輸」設計；須通知；免 bucket 配額；須在 App 可見（或符合背景啟動 Activity 的條件）時排程；使用者按 Stop 會殺整個行程且不呼叫 `onStopJob()`；系統可因約束不再滿足、判定執行過久、熱狀態、記憶體不足而停止 | 非資料傳輸的 agent loop 不是其設計用途；是否能過 Play：未確認。可考慮用於「雲端 LLM 大量傳輸」這類真正的傳輸，但不是載體 | https://developer.android.com/develop/background-work/background-tasks/persistent/user-initiated-data-transfer ；https://developer.android.com/about/versions/14/changes/user-initiated-data-transfers |

Android 16 的 JobScheduler 配額調整：依 bucket、是否在 top 狀態啟動、是否與 FGS 並行三個因素；影響 WorkManager、JobScheduler、DownloadManager。來源：https://developer.android.com/about/versions/16/behavior-changes-all

## 4. 行程被殺、Doze、Standby、廠牌

### 4.1 行程重要性

- 行程壽命由系統決定，不由 App 控制；FGS 屬「visible」層級，僅在必須保住前景行程時才會被殺；cached 行程隨時可被殺，且 Android 13 起 cached 行程可能得到有限或零執行時間；Android 14 起行程進入 cached 後不久，背景工作即被禁止。來源：https://developer.android.com/guide/components/activities/process-lifecycle ；https://developer.android.com/about/versions/14/behavior-changes-all
- 因此 Harness 在沒有 FGS 的狀態下（Task 暫停、FGS 已停）不能持續工作。

### 4.2 偵測與恢復

- `ActivityManager.getHistoricalProcessExitReasons()`／`ApplicationExitInfo`（API 30+）提供死因：`REASON_USER_REQUESTED`（Force stop 或從 Recents 滑掉）、`REASON_LOW_MEMORY`（部分裝置不支援，會回報為 `REASON_SIGNALED` + SIGKILL，可用 `ActivityManager.isLowMemoryKillReportSupported()` 檢查）、`REASON_EXCESSIVE_RESOURCE_USAGE`、`REASON_FREEZER`、`REASON_MEMORY_LIMITER`、`REASON_PERMISSION_CHANGE`、`REASON_PACKAGE_UPDATED`、`REASON_USER_STOPPED`、`REASON_CRASH`、`REASON_ANR`、`REASON_OTHER` 等；`getProcessStateSummary()` 可取回行程死前以 `ActivityManager.setProcessStateSummary(byte[])` 存入的資料。來源：https://developer.android.com/reference/android/app/ApplicationExitInfo
- 建議流程（設計建議，非來源明文）：每個 agent step 完成後把 Task 狀態寫入磁碟並用 `setProcessStateSummary` 存 checkpoint 指標；Application 啟動時查最近一筆 `ApplicationExitInfo`，若 Task 仍為 running，標記為「被中斷」，再以通知讓使用者點擊續跑（通知點擊是 FGS 啟動豁免之一，見 1.2）。
- 被殺後由系統自動重啟 FGS（如 `START_STICKY`）時是否受背景啟動限制：本次沒有一手來源，**未確認**。
- WorkManager 的排程在行程重啟與重開機後仍會保留（來源：https://developer.android.com/develop/background-work/background-tasks/persistent），可用來偵測「有 Task 被中斷」，但背景中的 worker 不能直接再啟動 FGS（除非符合豁免），所以只能改發通知。

### 4.3 Doze 與 App Standby

- Doze（螢幕關、未插電、靜止）：暫停網路、忽略 wake lock、延後 alarm／JobScheduler／sync；系統週期性開維護視窗。FCM 高優先訊息不受 Doze 執行限制。來源：https://developer.android.com/training/monitoring-device-state/doze-standby ；https://developer.android.com/topic/performance/power/power-details
- **FGS 是否豁免 Doze 的網路暫停：本次一手文件沒有明確說明，未確認。** power-details 的「app state」表列 FGS 行程網路「No restrictions」，「device state」表列 Doze 時網路「Restricted during doze」，兩者並列，未說明何者優先。實機驗證前，不應假設 Harness 在螢幕關閉且靜止時仍能呼叫雲端 LLM 或維持 CPU 運作。
- App Standby：使用者近期沒互動的 App 被判為 idle，但「行程在前景（Activity 或 FGS）」或「產生使用者看得到的通知」不會被判 idle；文件特別叮嚀不可為了避免 idle 而亂開 FGS。來源：https://developer.android.com/training/monitoring-device-state/doze-standby
- Standby bucket 影響 job、alarm、網路：Active／Working set／Frequent／Rare／Restricted，各有 job 配額；充電中沒有限制（Restricted bucket 例外）。FGS 行程的 job 仍依 bucket 配額（Android 16 起）。來源：https://developer.android.com/topic/performance/power/power-details
- Android 14 起，job 回呼逾時造成多次 ANR 可使 App 進入 restricted bucket。來源：https://developer.android.com/about/versions/14/behavior-changes-all
- 電池最佳化豁免：使用者可在設定中加入；`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 直接請求受 Play 政策限制，只在核心功能被 Doze／Standby 破壞時可用；文件的可接受用例表列「Task automation app（核心功能是排程自動化動作）」為可接受，但 Inquiry 是否算此類：未確認。使用者關閉電池最佳化同時也是 FGS 背景啟動的豁免條件之一。來源：https://developer.android.com/training/monitoring-device-state/doze-standby ；https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start

### 4.4 廠牌省電機制（Xiaomi、Samsung 等）

- 一手來源（developer.android.com）沒有記載各廠牌自訂的殺行程機制。
- 指標（社群網站，非一手來源，僅供找出要實機測試的廠牌）：https://dontkillmyapp.com/ 主張 Huawei、Xiaomi 最嚴重，其次 Samsung、OnePlus；Pixel／Android One 最少。各廠牌的具體設定路徑與是否仍適用於 Android 14+，**未確認**。
- 設計含意：廠牌殺行程不一定走 `ApplicationExitInfo` 的標準 reason（可能顯示為 `REASON_SIGNALED`／`REASON_OTHER`／`REASON_UNKNOWN`；此為推論），所以偵測邏輯應以「Task 狀態 = running 但行程是新的」為準，不依賴 reason 分類。

## 5. 背景切換到 Target App（Screen Takeover）

背景啟動 Activity 的限制（Android 10+）：Host App 不可見時只有下列情形可 `startActivity`：有可見視窗、是目前輸入法、從系統送出的 `PendingIntent`（如點通知）、持有 `SYSTEM_ALERT_WINDOW`、持有 `START_ACTIVITIES_FROM_BACKGROUND`、被獲准的服務綁定、由 launcher 發起、系統核心元件發起。來源：https://developer.android.com/guide/components/activities/background-starts

對 Inquiry 的含意：

- 沒有 AccessibilityService 的 Host App，無法在背景中自行把 Target App 拉到前景。需求上若要這麼做，必須在 Task 啟動、Host App 仍可見時完成，或以通知 `PendingIntent` 讓使用者點擊。
- `SYSTEM_ALERT_WINDOW` 是列表中的例外，但 Play 對此權限另有政策，本次未查，**未確認**。
- App Integration（Intent）同樣受此限制；若 Intent 會開啟 Target App 的 Activity，從背景會被擋。

## 中斷情況清單

| # | 情況 | 會發生什麼 | 可偵測？ | 來源 |
|---|---|---|---|---|
| 1 | 使用者在 Task Manager 按 Stop（Android 13+） | 整個行程被移除，無 callback | 下次啟動查 `REASON_USER_REQUESTED` | handle-user-stopping |
| 2 | 使用者 Force stop／從 Recents 滑掉 | 依 `ApplicationExitInfo` 文件歸為 `REASON_USER_REQUESTED`；滑掉時 FGS 是否存活：未確認 | 事後查 | ApplicationExitInfo |
| 3 | 低記憶體（LMK） | 行程被殺；FGS 行程在 visible 層，較晚被殺 | `REASON_LOW_MEMORY`，部分裝置顯示為 SIGKILL | process-lifecycle；ApplicationExitInfo |
| 4 | Android 17 App 記憶體上限 | 行程因超限被殺 | `REASON_MEMORY_LIMITER` | android 17 behavior-changes-all |
| 5 | `dataSync` 逾時（target 35+，6 小時／24 小時） | `onTimeout()` 後數秒內須 `stopSelf()`，否則 crash；之後不可再啟動，直到使用者帶 App 回前景 | `onTimeout` callback | timeout |
| 6 | `shortService` 逾時（約 3 分鐘） | ANR | `onTimeout` callback | service-types |
| 7 | 背景啟動 FGS 被拒 | `ForegroundServiceStartNotAllowedException` | 例外 | restrictions-bg-start |
| 8 | 缺類型宣告或權限 | `MissingForegroundServiceTypeException`／`SecurityException`，可能使 App crash | 例外 | fgs-types-required |
| 9 | FGS 結束或 Task 暫停後進入 cached | 背景工作被禁止，行程可隨時被殺 | 無 | behavior-changes-all (14) |
| 10 | Doze（螢幕關、靜止、未插電） | 網路暫停、wake lock 被忽略；FGS 是否豁免：未確認 | 需實機測 | doze-standby |
| 11 | App Standby Bucket 降級 | 一般 job、alarm 配額降低；FGS 本身不受影響（job 受影響） | `UsageStatsManager.getAppStandbyBucket()` | power-details |
| 12 | 權限變更、App 更新、使用者切換 | 行程被殺 | 對應 `REASON_*` | ApplicationExitInfo |
| 13 | 裝置重開機 | 行程消失；`BOOT_COMPLETED` 可啟動 FGS，但 target 15+ 對 `dataSync`、`mediaPlayback`、`mediaProjection`、`phoneCall` 有限制 | 開機廣播 | restrictions-bg-start；service-types |
| 14 | 廠牌省電機制（Xiaomi、Samsung 等） | 行程被殺或限制自啟動 | 僅能以「Task 為 running 但行程為新」推斷 | dontkillmyapp.com（社群，非一手） |
| 15 | Host App 在背景時需要開啟 Target App | `startActivity` 被擋 | Logcat／行為 | background-starts |
| 16 | Harness 自己所在的 FGS 通知被使用者滑掉（Android 14+） | 通知可被滑掉；是否因此停止服務：未確認 | – | android 14 behavior-changes-all |

## 待確認項目（本研究未解決）

1. Play 是否核准以 `specialUse` 宣告「agent 執行」，以及 `specialUse` 實際上有無系統執行時間上限（文件未列，非明文保證）。
2. FGS 在 Doze 下對網路與 CPU 的實際行為。
3. 從 Recents 滑掉時 FGS 是否存活；被殺後 `START_STICKY` 的重啟是否受背景啟動限制。
4. WorkManager 在背景以 `setForeground` 啟動 FGS 時，是否受 FGS 背景啟動限制的完整行為。
5. `SYSTEM_ALERT_WINDOW` 的 Play 政策。
6. 各廠牌殺行程機制在 Android 14+ 的最新狀態。
7. Android 17 完整 release notes 中與背景執行相關的其他變更。

## 來源

一手來源（Android 官方文件、AOSP、Play 政策）：

- https://developer.android.com/develop/background-work/services/fgs
- https://developer.android.com/develop/background-work/services/fgs/changes
- https://developer.android.com/develop/background-work/services/fgs/service-types
- https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- https://developer.android.com/develop/background-work/services/fgs/timeout
- https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping
- https://developer.android.com/about/versions/14/changes/fgs-types-required
- https://developer.android.com/about/versions/14/changes/user-initiated-data-transfers
- https://developer.android.com/about/versions/14/behavior-changes-all
- https://developer.android.com/about/versions/15/behavior-changes-15
- https://developer.android.com/about/versions/16/behavior-changes-all
- https://developer.android.com/about/versions/17/behavior-changes-all
- https://developer.android.com/develop/background-work/background-tasks/persistent
- https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running
- https://developer.android.com/develop/background-work/background-tasks/persistent/user-initiated-data-transfer
- https://developer.android.com/develop/background-work/background-tasks/optimize-battery
- https://developer.android.com/topic/performance/power/power-details
- https://developer.android.com/training/monitoring-device-state/doze-standby
- https://developer.android.com/guide/components/activities/process-lifecycle
- https://developer.android.com/guide/components/activities/background-starts
- https://developer.android.com/reference/android/app/ApplicationExitInfo
- https://developer.android.com/reference/android/accessibilityservice/AccessibilityService
- https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/accessibility/java/com/android/server/accessibility/AccessibilityServiceConnection.java
- https://support.google.com/googleplay/android-developer/answer/9888379
- https://support.google.com/googleplay/android-developer/answer/13392821

同系列研究：

- https://github.com/inquiry-dev/inquiry-planning/issues/3 （Play 政策與 AccessibilityService）

非一手來源（僅作指標）：

- https://dontkillmyapp.com/ （社群維護，廠牌行為指標）
