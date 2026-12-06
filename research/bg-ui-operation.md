# 背景 UI Operation 的可行性：能否不發生 Screen Takeover

對應 ticket：inquiry-dev/inquiry-planning#2。研究日期：2026-12-07。只用一手來源（developer.android.com、AOSP 原始碼、官方 repo）。無法確認的地方明確標示「未確認」。名詞沿用 GLOSSARY.md（Host App、Target App、UI Operation、Screen Takeover）。

## 結論

**對「一般 App（非系統、非預裝、無 root、無 shell 權限）」而言：不可行。** Host App 沒有任何受支援的路徑，能把別人的 Target App 放到使用者看不到的地方做 UI Operation，同時又不發生 Screen Takeover。

**有條件可行的唯一路徑**是讓 Host App 取得 shell（adb）身分，再把 Target App 啟動到 Host App 自己建立的 VirtualDisplay 上（scrcpy `--new-display` 就是這個做法）。條件是 User 必須自己開啟開發人員選項與無線偵錯並完成配對，這不是 SDK 能靜默完成的流程，也不屬於一般 App 的權限範圍。這條路在各 Android 版本與各家 OEM 上的穩定性，本研究未能確認。

關鍵理由（細節見下文）：

1. **卡點在「啟動」而不在 AccessibilityService。** AccessibilityService 的 API 本身已經是多螢幕感知的（`getWindowsOnAllDisplays()`、`GestureDescription.Builder.setDisplayId()`），但第三方 App 建立的 VirtualDisplay 是「非 trusted display」，把別人的 Activity 放上去需要 Target 自己宣告 `allowEmbedded`，加上 `ACTIVITY_EMBEDDING`（`signature|privileged`）權限或該 UID 已在該螢幕上。`ADD_TRUSTED_DISPLAY` 是 `signature|role`，一般 App 拿不到。
2. **MediaProjection 只能擷取畫面，不能把 Target 搬到看不見的地方。** 它建出來的 VirtualDisplay 是鏡像（`VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`），內容仍是使用者正在看的螢幕，而且每次 session 都要 User 同意、Android 15 QPR1 起還有狀態列提示。
3. **分割畫面／桌面模式只是「兩個都看得到」，不是「看不到」。** 使用者仍然看到 Target App，只是沒有佔滿全螢幕，而且是否生效由系統與 OEM 決定（best effort）。
4. **「Takeover 後自動切回」只能做到有限版本。** Host App 能可靠回到的只有自己的 task；使用者原本在看的那個 App，第三方沒有受支援的方式查到或切回（`getRecentTasks()`／`getRunningTasks()` 對第三方只回傳自己的 task）。見「Takeover 後切回」一節。

對 Inquiry 的含意：設計上應把 Screen Takeover 視為 UI Operation 的常態成本，而不是可以工程手段消除的例外。要降低干擾，方向是 (a) 優先用 App Integration，(b) 把 Takeover 時間縮到最短並讓 User 看得到、停得下來，(c) 把 shell 路徑當成進階、可選的模式另行評估。

## 1. 在 VirtualDisplay 上啟動別人的 Activity 需要什麼

### 1.1 `ActivityOptions.setLaunchDisplayId`

官方文件：「An app can launch activities on public displays or displays where the app already has activities. Otherwise, trying to launch on a display for which `ActivityManager.isActivityStartAllowedOnDisplay(Context,int,Intent)` returns `false` (such as a private display or providing an invalid display id) will result in an exception.」另外，在沒有 `FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS` 的裝置上會被忽略。
來源：https://developer.android.com/reference/android/app/ActivityOptions

`ActivityManager.isActivityStartAllowedOnDisplay` 的說明：「Some launch restrictions may apply to secondary displays that are private, virtual, or owned by the system, in which case an activity start may throw a `SecurityException`.」
來源：https://developer.android.com/reference/android/app/ActivityManager

### 1.2 實際的檢查邏輯（AOSP `ActivityTaskSupervisor.isCallerAllowedToLaunchOnDisplay`，main 分支）

依序為：

1. 呼叫端持有 `INTERNAL_SYSTEM_WINDOW` 就直接放行。
2. 若目標螢幕**不是 trusted display**：目標 Activity 必須有 `ActivityInfo.FLAG_ALLOW_EMBEDDED`，否則拒絕；而且呼叫端必須持有 `ACTIVITY_EMBEDDING`，或其 UID 已存在於該螢幕上，否則拒絕。
3. 若是 public display，檢查通過後回傳該使用者在該螢幕是否可見。
4. 若是 private display：只有螢幕 owner UID，或該 UID 已在該螢幕上，才放行；否則記錄 "Launch on display check: denied"。

來源：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/wm/ActivityTaskSupervisor.java

註：此為 main 分支的內容。Android 12–16 各版本之間這段邏輯的差異，本研究沒有逐版比對，**未確認**。

`android:allowEmbedded` 的官方說明：「Indicate that the activity can be launched as the embedded child of another activity.」是 Target App 自己宣告的屬性，Host App 無法替它決定。
來源：https://developer.android.com/reference/android/R.attr

另外，官方的 Activity Embedding 信任模型也指出，跨 App 嵌入需要被嵌入的 App 主動 opt-in（`knownActivityEmbeddingCerts` 或 `allowUntrustedActivityEmbedding`），以防 clickjacking。
來源：https://developer.android.com/develop/ui/views/layout/activity-embedding

### 1.3 各權限，一般 App 拿得到哪些

下表的 protectionLevel 取自 AOSP `core/res/AndroidManifest.xml`（main 分支）。
來源：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/res/AndroidManifest.xml

| 權限 | protectionLevel | 一般 App |
| --- | --- | --- |
| `ADD_TRUSTED_DISPLAY` | `signature\|role` | 拿不到 |
| `INTERNAL_SYSTEM_WINDOW` | `signature\|module\|recents` | 拿不到 |
| `ACTIVITY_EMBEDDING` | `signature\|privileged` | 拿不到 |
| `CAPTURE_VIDEO_OUTPUT` | `signature` | 拿不到 |
| `ADD_ALWAYS_UNLOCKED_DISPLAY` | `signature\|role` | 拿不到 |
| `CREATE_VIRTUAL_DEVICE` | `internal\|role` | 拿不到 |
| `START_ACTIVITIES_FROM_BACKGROUND` | `signature\|privileged\|vendorPrivileged\|oem\|verifier\|role` | 拿不到 |
| `REORDER_TASKS` | `normal` | 拿得到 |

補充：
- `EMBED_ANY_APP_IN_UNTRUSTED_MODE`（`internal|role`）的註解寫著「For now, this permission is only granted to the Assistant application selected by the user.」與 #4（AppFunctions 限系統助理）的結論方向一致。同一份 manifest。
- `ADD_TRUSTED_DISPLAY` 對應哪個 role 的細節，manifest 內未註明，本研究**未確認**。`MANAGE_ACCESSIBILITY` 的註解寫「The only approved role for this permission is COMPANION_DEVICE_APP_STREAMING」，顯示 role 型權限多半綁在 Companion Device 的 app streaming 等受審核情境，但這是間接推論，不是 `ADD_TRUSTED_DISPLAY` 的直接證據。

### 1.4 `DisplayManager.createVirtualDisplay` 的旗標與權限

來源：https://developer.android.com/reference/android/hardware/display/DisplayManager 與 DisplayManagerService 原始碼 https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/display/DisplayManagerService.java

- 預設建立的是 private、非 presentation、非 secure 的虛擬螢幕。官方文件：「A private virtual display belongs to the application that created it. Only the owner of a private virtual display and the apps that are already on that display are allowed to place windows upon it.」
- `VIRTUAL_DISPLAY_FLAG_PUBLIC`：不需特殊權限，但沒有加 `OWN_CONTENT_ONLY` 時會變成自動鏡像，而自動鏡像要 `CAPTURE_VIDEO_OUTPUT`／`CAPTURE_SECURE_VIDEO_OUTPUT` 或 MediaProjection。
- `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`：官方文件寫明那些權限「are reserved for use by system components and are not available to third-party applications」，替代方案是合法的 `MediaProjection`。
- `VIRTUAL_DISPLAY_FLAG_SECURE`：需要 `CAPTURE_SECURE_VIDEO_OUTPUT`，一般 App 沒有。因此 Target 上的 secure window（`FLAG_SECURE`）在一般 App 建的虛擬螢幕上會被塗黑。官方文件：「The content of secure windows will be blanked if shown on this display.」
- 要求 TRUSTED 旗標、自己的 display group 等，原始碼會丟出 "Requires ADD_TRUSTED_DISPLAY permission to create a trusted virtual display."。

**推論**：因為一般 App 無法建立 trusted display，它建出來的虛擬螢幕只能是 untrusted，所以 1.2 的第 2 條（`allowEmbedded` + `ACTIVITY_EMBEDDING`）就是無法繞過的門檻。此推論是由 DMS 與 ActivityTaskSupervisor 兩段原始碼合併得出，未實機驗證。

## 2. AccessibilityService 能不能讀／操作非預設螢幕

可以，API 層面是支援的，但前提是 Target 的視窗已經在那個螢幕上。

- `AccessibilityService.getWindowsOnAllDisplays()`：「Gets the windows on the screen of all displays.」回傳 `SparseArray<List<AccessibilityWindowInfo>>`，key 是 display id；`getWindows()` 只涵蓋預設螢幕。
- `AccessibilityWindowInfo.getDisplayId()`：「Returns the ID of the display this window is on」。
- `GestureDescription.Builder.setDisplayId(int)`：「Sets the id of the display to dispatch gestures.」搜尋結果指出自 API 30 加入（第二手整理自官方 reference 頁；官方頁面內文抓取時未直接顯示 API level，嚴格說此點屬**部分確認**）。
- `AccessibilityService.takeScreenshot(int displayId, ...)` 也接受 display id。

來源：
https://developer.android.com/reference/android/accessibilityservice/AccessibilityService
https://developer.android.com/reference/android/accessibilityservice/GestureDescription.Builder
https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/accessibility/AccessibilityWindowInfo.java

**未確認**：AccessibilityService 對「Host App 自己建立的 private／untrusted 虛擬螢幕」上的視窗是否一律回報，官方文件沒有說明；搜尋到的 AOSP commit 提到非預設螢幕的視窗清單只有在該螢幕有視窗變更事件後才會初始化，以及 `TYPE_VIRTUAL` 螢幕有特殊處理，但沒有找到明確的行為保證。由於第 1 節已說明 Target 根本放不上去，這個問題對一般 App 是次要的。

## 3. 替代方案

### 3.1 MediaProjection（含 Android 14+ 的單一 App 分享）

- 官方文件：Android 14 起使用者可以只分享單一 App 視窗；Android 15 QPR1 起狀態列有明顯的 chip，使用者可點擊停止；螢幕鎖定時自動停止。
- 每次 session 都要使用者同意；Android 14+ 重複使用同一個 token 或對同一個 `MediaProjection` 呼叫 `createVirtualDisplay()` 兩次會丟 `SecurityException`。
- 需要宣告 foreground service type `mediaProjection`。
- `createVirtualDisplay()` 範例使用的是 `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`，也就是「把真實螢幕或某個 App 視窗鏡像到 Surface」，**不是**讓 Target 在別處執行。

結論：它能「看」（擷取像素），但不能把 Target 搬離使用者的螢幕，也不能操作。而且畫面是使用者正在看的內容。與 #3 的 Play policy 結論無關，純技術上就不能解決 Screen Takeover。
來源：https://developer.android.com/media/grow/media-projection

### 3.2 分割畫面（`FLAG_ACTIVITY_LAUNCH_ADJACENT`）

- 官方文件：Android 12L 起該旗標讓全螢幕 App 進入分割畫面並把目標 Activity 啟動到相鄰視窗；需搭配 `FLAG_ACTIVITY_NEW_TASK`；「The system makes a best effort to do this, but it is not guaranteed to happen.」
- OEM 可在舊版本啟用 12L 行為。
- Target 設定 `resizeableActivity="false"` 時，在小螢幕上不會進入多視窗（會佔滿全螢幕）。Android 16 起，smallestWidth >= 600dp 的大螢幕會忽略此限制，小螢幕仍受限。
- 結果：使用者仍看得到 Target，只是縮小；Host 與 Target 同時可見。這是「半個 Takeover」，不是背景執行。

來源：https://developer.android.com/develop/ui/views/layout/support-multi-window-mode

### 3.3 子母畫面（PiP）

`ActivityOptions.makeLaunchIntoPip` 的說明是「This is normally used by a Host activity to start another activity that will directly enter picture-in-picture upon its creation.」，這裡的 Host 指同一個 App 內的 activity，Target App 是否會接受以 PiP 啟動，文件沒有說明，**未確認**；而且 PiP 視窗本來就是可見的。

### 3.4 桌面模式／連接外接螢幕

官方多視窗文件提到桌面視窗模式「can be enabled by manufacturers of large screen devices」，並以 `ActivityOptions.setLaunchBounds()` 控制視窗。這些屬於使用者可見的視窗，不是隱藏執行。Android 16 與 17 的桌面模式／connected display 官方頁面（desktop-windowing）本次抓取回傳 404，**未確認**其細節與 App 能否以程式啟動別的 App 到外接螢幕。

### 3.5 shell 身分（adb／Shizuku 類）

- AOSP 的 Shell 套件 manifest 宣告了 `INTERNAL_SYSTEM_WINDOW`、`CAPTURE_VIDEO_OUTPUT`、`MANAGE_ACTIVITY_TASKS`、`ACTIVITY_EMBEDDING`，沒有宣告 `ADD_TRUSTED_DISPLAY`。依 1.2，持有 `INTERNAL_SYSTEM_WINDOW` 即可在任何螢幕上啟動 Activity。
  來源：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/packages/Shell/AndroidManifest.xml
- scrcpy 的官方文件展示了這條路：`scrcpy --new-display=1920x1080 --start-app=<package>` 建立新的虛擬螢幕並在上面啟動 App；虛擬螢幕關閉時，上面的 App 預設會被銷毀（`--no-vd-destroy-content` 可改為搬回主螢幕）；某些裝置上虛擬螢幕沒有 launcher，會顯示壞掉的 UI（可用 `--no-vd-system-decorations`）；IME 預設出現在預設螢幕（`--display-ime-policy=local`）。
  來源：https://raw.githubusercontent.com/Genymobile/scrcpy/master/doc/virtual-display.md
- 以上是 scrcpy 行為，不等於「App 內嵌 SDK」可行：SDK 如何在 App 進程內取得 shell 身分（例如無線偵錯自連），需 User 手動啟用開發人員選項與配對；這部分本研究沒有逐項查證，**未確認**。scrcpy 對最低 Android 版本的要求，本次抓取的頁面沒有寫，**未確認**。

## 4. 各 Android 版本與廠牌差異

已確認的版本事實：

| 版本 | 事實 | 來源 |
| --- | --- | --- |
| Android 12L（API 32） | `FLAG_ACTIVITY_LAUNCH_ADJACENT` 可讓全螢幕 App 進入分割畫面並啟動相鄰視窗；Activity Embedding 開始支援大螢幕 | multi-window 與 activity-embedding 官方頁 |
| Android 14（API 34） | MediaProjection 單一 App 分享；token 只能用一次；`mediaProjection` FGS type 必填；sender 預設不再附帶 BAL 特權 | media-projection、background-starts 官方頁 |
| Android 15（API 35） | PendingIntent 建立者預設不再附帶 BAL 特權；15 QPR1 起 MediaProjection 狀態列 chip 與鎖屏自動停止 | 同上 |
| Android 16（API 36） | 大螢幕（smallest width >= 600dp）忽略 `resizeableActivity` 等限制；`MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE` 新增；Strict Mode 可偵測被擋的 BAL | multi-window、ActivityOptions、background-starts 官方頁 |
| Android 17（API 37） | `makeTaskLaunchBehind()` 被標為 deprecated（理由：「starting an Activity behind the current task lacks transparency and violates user expectations」）；targetSdk 37 的 App 可 opt-in 阻擋跨 UID 的 task 內啟動（`allowCrossUidActivitySwitchFromBelow`）；`IntentSender.sendIntent()` 需 sender opt-in | ActivityOptions、background-starts 官方頁 |

廠牌（Samsung、Xiaomi、Pixel）差異：官方文件只有一句通用警語，「Device manufacturers can override these multi-window behaviors.」（multi-window 頁面），以及 MediaProjection 頁面指出 OEM 可覆寫單一 App 分享的 opt-out。**各家具體行為（Samsung DeX／Good Lock、Xiaomi 自由視窗、Pixel 桌面模式等）本研究沒有一手來源可引用，未確認。** 建議若走 shell 路徑，之後另開 ticket 做實機矩陣測試。

## 5. 「Takeover 後自動切回原畫面」的可靠做法與限制

先決條件：Host App 要啟動 Target App 的 Activity，本身就受 Background Activity Launch 限制。官方列出的例外包括：App 有可見視窗、使用者授予 `SYSTEM_ALERT_WINDOW`、`START_ACTIVITIES_FROM_BACKGROUND`、IME、系統發出的 PendingIntent 等。AccessibilityService 不在這份官方例外清單內。
來源：https://developer.android.com/guide/components/activities/background-starts

做法與限制：

1. **回到 Host App 自己的 task**：`ActivityManager.AppTask.moveToFront()`（「Bring this task to the foreground」；`getAppTasks()` 只管自己的 task），或 `moveTaskToFront()`（需 `REORDER_TASKS`，normal 權限，一般 App 可取得）。來源：https://developer.android.com/reference/android/app/ActivityManager.AppTask 、 https://developer.android.com/reference/android/app/ActivityManager 。但 Takeover 後 Host 已經沒有可見視窗，這個呼叫本身是否被 BAL 擋下，官方這兩頁沒有明說，**未確認**；若擋下，需靠 `SYSTEM_ALERT_WINDOW` 等例外（可見的 overlay 視窗，本身又是另一種打擾，且 #3 已討論相關 policy）。
2. **回到「使用者原本在看的 App」**：官方文件指出 `getRecentTasks()`／`getRunningTasks()` 自 API 21 起「no longer available to third party applications」，只回傳呼叫者自己的 task 和少數非敏感 task（如 home）。也就是說，Host App 沒有受支援的方式知道使用者在 Takeover 前看的是哪個 App 的哪個 task，更不能把那個 task 帶回前景。可行的替代只能是：由 Host 在 Takeover 前自己記錄（例如若使用者是從 Host 的 UI 發起任務，則「原畫面」就是 Host 本身），或在結束後交給使用者按返回／最近工作。以 AccessibilityService 的全域動作（返回、最近工作）模擬，這點官方頁面本次沒有抓取驗證，**未確認**。
3. **跨 UID task 規則趨嚴**：Android 17 的 task hijacking 防護（targetSdk 37 opt-in）會限制跨 UID 在 task 內啟動 Activity 與把其他 task 帶到前景，未來 Target App 可能主動拒絕被別人插入。來源同 background-starts 頁。（頁面文字寫「Android 15 introduces new rules for apps targeting API level 37 or higher」，版本標示與 API 37 對不上，官方文字本身不一致，這裡依 API 37 解讀並標註此疑點。）
4. 平台方向：`makeTaskLaunchBehind()`（背景啟動 task）已被 deprecated，理由是違反使用者預期，顯示平台不打算提供「把別人的 task 悄悄放到後面」的能力。來源：ActivityOptions 官方頁。

實務結論：切回是 best effort，不是保證。可靠的只有「回到 Host 自己的畫面」，且需要 BAL 例外；「回到使用者原本的 App」沒有受支援的 API。

## 6. 未確認事項彙整

- Android 12–16 逐版的 `isCallerAllowedToLaunchOnDisplay` 差異（只讀了 main）。
- `ADD_TRUSTED_DISPLAY` 所屬 role 與第三方取得的可能性。
- AccessibilityService 對第三方建立的虛擬螢幕上的視窗是否一律回報。
- `GestureDescription.Builder.setDisplayId` 的 API level（第二手為 30，官方頁面本文未直接顯示）。
- Samsung／Xiaomi／Pixel 各家的具體差異。
- shell 路徑在 App 內如何取得、scrcpy 的最低 Android 版本。
- `AppTask.moveToFront()` 在無可見視窗時是否受 BAL 限制。
- Android 16／17 桌面模式與外接螢幕的程式化啟動能力（官方頁面 404）。
- PiP 是否能用於 Target App。

## 來源

- ActivityOptions：https://developer.android.com/reference/android/app/ActivityOptions
- ActivityManager：https://developer.android.com/reference/android/app/ActivityManager
- ActivityManager.AppTask：https://developer.android.com/reference/android/app/ActivityManager.AppTask
- DisplayManager：https://developer.android.com/reference/android/hardware/display/DisplayManager
- AccessibilityService：https://developer.android.com/reference/android/accessibilityservice/AccessibilityService
- GestureDescription.Builder：https://developer.android.com/reference/android/accessibilityservice/GestureDescription.Builder
- R.attr（allowEmbedded）：https://developer.android.com/reference/android/R.attr
- Media projection：https://developer.android.com/media/grow/media-projection
- Multi-window 支援：https://developer.android.com/develop/ui/views/layout/support-multi-window-mode
- Activity embedding：https://developer.android.com/develop/ui/views/layout/activity-embedding
- Background activity starts：https://developer.android.com/guide/components/activities/background-starts
- AOSP ActivityTaskSupervisor：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/wm/ActivityTaskSupervisor.java
- AOSP DisplayManagerService：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/display/DisplayManagerService.java
- AOSP core AndroidManifest：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/res/AndroidManifest.xml
- AOSP Shell AndroidManifest：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/packages/Shell/AndroidManifest.xml
- AOSP AccessibilityWindowInfo：https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/accessibility/AccessibilityWindowInfo.java
- scrcpy virtual display：https://raw.githubusercontent.com/Genymobile/scrcpy/master/doc/virtual-display.md
- 同層研究：#3 Play policy（https://github.com/inquiry-dev/inquiry-planning/issues/3）、#4 AppFunctions（https://github.com/inquiry-dev/inquiry-planning/issues/4）
