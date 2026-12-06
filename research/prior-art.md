# 現有手機 agent 與 SDK 的做法調查（prior-art）

對應票：inquiry-dev/inquiry-planning#7。調查日期：2026-12-07。
來源原則：只用官方 repo／README、論文本身（arXiv）、官方文件與平台廠商文件。每項主張附來源編號（見文末來源清單）。查不到或只有二手資料者標「未確認」。

---

## 結論

### 一句話

手機 agent 的共同做法是「每步重讀畫面（無障礙樹為主、截圖為輔）→ 模型選一個動作 → 執行 → 驗證」的迴圈。Inquiry 第一版 Harness 最該做的是三件事：**把迴圈本身做穩**（步數上限、取消、重複失敗偵測、結果驗證）、**把授權與敏感操作的確認做成 Harness 內建的一等公民**、**以 Host Tool 與 App Integration 為優先通道、UI Operation 為後備通道**。通用 SDK 裡的 subagent、plan mode、雲端 session store 等概念，第一版不該搬。

### 候選 v1 Harness 功能清單

「誰有做」欄標註有此設計的來源。「做事者」欄說明在 Inquiry 中由 Harness、Developer、User 還是模型負責。

| # | 候選功能 | 做事者 | 誰有做 | 為什麼需要 |
|---|---|---|---|---|
| 1 | **Agent 迴圈 + 步數／花費上限**：模型回覆 → 執行工具 → 結果回灌，直到沒有工具呼叫；`maxSteps`、結果有明確終止原因（成功／超過步數／錯誤） | Harness | Claude Agent SDK [S10]；Mobilerun `--steps` [S1]；Computer Use 文件建議 `max_iterations` [S12] | 手機 agent 每步要截圖或讀樹，成本高；沒上限會失控。Computer Use 文件指出每張截圖約 1,000–1,800 input tokens [S12] |
| 2 | **工具註冊（Host Tool）**：Developer 把 Host App 既有函式以名稱、說明、型別化參數註冊，Harness 負責 schema 與驗證 | Developer 註冊；Harness 驗證與呼叫 | Claude Agent SDK custom tools [S10]；OpenAI Agents SDK function tools 自動產生 schema [S14]；Android AppFunctions 以註解宣告函式並由 KDoc 描述 [S6] | 這是 Inquiry 與純 UI 自動化框架最大的差異點：直接呼叫比點畫面可靠。AppFunctions 的設計也驗證「App 把自己當工具伺服器」的方向 [S6] |
| 3 | **App Integration 通道（Intent／已公開 API）**：優先於 UI Operation | Harness 路由；Developer 可設定 | Google 的做法是 AppFunctions 為主、UI 自動化為「尚無專屬整合時」的後備 [S7]；AutoDroid 與 AppAgent 則純走 UI（無此通道）[S4][S5] | 結構化通道成功率高、不佔用螢幕、不碰 Play 政策風險（見第 6 項）。Google 自己也是這個優先順序 [S7] |
| 4 | **UI Operation 工具集**（無障礙服務）：讀取畫面（無障礙樹）、tap／swipe／輸入文字／返回／開啟 App、可選截圖 | Harness（User 事先授權無障礙服務） | Mobilerun：無障礙樹 + 截圖，`--vision` 加截圖、`--vision-only` 純截圖 [S1]；mobile-use：以無障礙樹為主 [S3]；AppAgent：截圖為主，並疊加數字標籤 [S4]；Android 官方：`canRetrieveWindowContent`、`dispatchGesture`、`performAction` [S9] | 沒有 Host Tool 或 App Integration 可用時的唯一通道。畫面表示建議「樹為主、截圖為選配」，原因見細節 2 |
| 5 | **動作後驗證與重複失敗偵測**：輸入文字後讀回、對照畫面檢查目標達成、同一動作連續失敗時換策略或終止 | Harness | mobile-use：讀回輸入文字、以裝置上證據驗證目標、偵測重複失敗，消融實驗中這些機制提高 11.7 個百分點 [S3a]；Computer Use 文件建議每步後截圖並檢查是否成功，因為模型「有時會假設動作成功」[S12]；Mobile-Agent-v2 的 reflection agent [S8] | 模型會誤判動作成功。這是有數據支撐的少數幾個「便宜但有效」的機制 |
| 6 | **使用者授權與敏感操作確認（Harness 層）**：每個工具可標記「需核准」；核准由 Host App 的 UI 回呼完成；密碼、付款、登入、最終送出一律暫停交給 User | Harness 強制；Developer 提供核准 UI；User 決定 | Claude Agent SDK：`canUseTool` 回呼、deny 規則優先、hooks 可否決 [S11]；OpenAI Agents SDK：`needs_approval` 與可序列化的暫停狀態 [S15]；Gemini screen automation：逐 App 授權、最終步驟需確認、密碼與付款時暫停讓使用者接手 [S7a]；Computer Use 文件：重大動作交由人確認 [S12] | 防誤操作與 prompt injection 的最後一道防線。Gemini 官方頁面自己承認防護「不保證」並要求使用者監看 [S7a] |
| 7 | **使用者隨時可見、可停止、可接手**：進度通知、「停止任務」、可接手（Take control） | Harness 提供事件；Host App 呈現 | Gemini：View progress／Stop task／Take control [S7a]；Android 官方稱使用者可在任何時刻切換為手動 [S7] | 手機螢幕是 User 的，Screen Takeover 會搶走使用者眼前的畫面（見 GLOSSARY）。需要明確的取消語意 |
| 8 | **串流事件 + 取消**：Harness 對外發出結構化事件（訊息、工具呼叫、工具結果、結束、壓縮邊界），可中途取消 | Harness | Claude Agent SDK 的訊息類型串流 [S10]；OpenAI Agents SDK 串流與 tracing [S14]；Mobilerun 軌跡儲存與 tracing [S1] | Host App 要畫 UI（進度、確認視窗）與除錯，必須有事件流。取消在 Claude／OpenAI 文件中的細節未逐項確認 |
| 9 | **Context 管理**：工具輸出截斷、舊截圖／舊畫面快照剪除、超過門檻時摘要壓縮；穩定的前綴放前面以利 prompt cache | Harness | Claude Agent SDK 自動 compaction 並發出 `compact_boundary` [S10]；Computer Use 文件：超過 20 張圖時限制更嚴，建議分批剪除以維持 cache [S12]；OpenAI Agents SDK 的 session limit 與 compaction wrapper [S16] | 每步 UI 狀態很大，幾十步就會塞滿 context。手機任務的壓縮重點是「舊畫面丟掉、保留已完成的子目標」 |
| 10 | **Task 層的簡單 session（持久化最近的訊息與狀態，可恢復）** | Harness；儲存位置由 Host App 決定 | Claude Agent SDK sessions（resume／fork）[S10]；OpenAI Agents SDK sessions，並警告 SQLite 後端不驗證資料列 [S16] | App 被系統殺掉、使用者切走是手機常態；需要可恢復。第一版只做「恢復」，不做 fork／分支 |
| 11 | **Host 提供的 prompt injection 防線**：把畫面文字與工具結果當「不可信資料」；任務期間限制可用工具與可存取的 Target App；高風險工具永遠要確認 | Harness 提供機制；Developer 設政策 | Claude Computer Use 文件：模型可能照做畫面內容中的指令，建議隔離敏感資料與動作 [S12]；Gemini：限制只在相關 App 內活動 [S7a]；論文：GhostEI-Bench、Not an A11y 顯示現有框架都脆弱 [S18][S19] | 現有開源手機 agent 幾乎沒做這塊，實測攻擊成功率很高（見細節 5）。這是 Inquiry 可以做出差異的地方 |
| 12 | **每個工具與每個 Target App 的允許清單／拒絕清單** | Developer 設定；User 可覆寫 | Claude Agent SDK allow／deny 規則 [S11]；Gemini 逐 App 授權 [S7a] | 最小權限；也是 prompt injection 的爆炸半徑控制 |
| 13 | **Tracing／軌跡紀錄（可關閉，預設不離開裝置）** | Harness；Developer 決定是否匯出 | Mobilerun 的 Phoenix／Langfuse 與軌跡儲存 [S1]；OpenAI Agents SDK 內建 tracing [S14] | 手機 agent 的失敗多半要看「當時畫面」才能除錯。但軌跡含 User 螢幕內容，隱私要求高，故預設留在裝置 |

### 第一版「不要做」的候選（附理由）

| 概念 | 來源 | 為什麼先不搬 |
|---|---|---|
| Subagent／handoff | Claude Agent SDK [S13]、OpenAI Agents SDK [S14] | 這兩者的主要價值是隔離 context 與平行化 [S13]。手機同一時間只有一個前景畫面，UI Operation 無法平行；而且每個 subagent 都有自己的模型呼叫成本 [S13]。mobile-use 的多 agent 拆分（規劃／子目標／決策／執行）來自工作流程設計，不是通用 subagent 機制 [S3a]。若 context 壓力真的出現，可先用「壓縮」解 |
| Plan mode／auto 分類器模式 | Claude Agent SDK [S11] | 為程式碼編輯場景設計。手機 v1 用「需核准／不需核准」兩種工具標記即可 |
| 檔案型 memory（CLAUDE.md、skills、plugins） | Claude Agent SDK [S10] | 假設有檔案系統與專案目錄；手機 v1 用 Task 內 session 即可。跨 Task 的長期記憶屬後續議題（未調查） |
| 雲端 session store／多主機恢復 | Claude Agent SDK [S10] | Inquiry 的 loop 在裝置上，不需要 |
| 探索階段離線建構 App 知識庫 | AppAgent、AutoDroid [S4][S5] | 對任意 Target App 有效，但需要探索流程與儲存；可作為 v2 候選。Host Tool 已涵蓋 Developer 自己的 App |
| Guardrails 平行執行（輸入／輸出驗證） | OpenAI Agents SDK [S14] | 與第 6、11 項重疊；v1 先用工具層核准，不另做獨立 guardrail 框架 |

---

## 細節

### 1. 開源手機 agent 與框架

- **AppAgent**（腾讯）：以多模態模型操作 App，動作空間簡化為點擊與滑動，不需要 App 後端存取；透過「自主探索」或「觀看人類示範」建立知識庫，部署時查詢 [S4][S4a]。README 說明截圖為主要輸入，並在互動元素上疊加數字標籤；沒有文件時「不保證成功」；需要多模態模型，GPT-4V 每次請求約 US$0.03；設定需要 adb [S4]。論文摘要稱在 10 個 App、50 多個任務上測試，未給具體指標（未確認數字）[S4a]。
- **Mobile-Agent 系列**（X-PLUG／通義實驗室）：v1 單 agent；v2 拆成規劃、決策、反思三個 agent 加上記憶單元，論文稱任務完成率比單 agent 版本高 30% 以上 [S8][S8a]。v3 與 GUI-Owl 屬預印本，成績為自報 [S8]。
- **DroidRun／Mobilerun**（repo 現名 `droidrun/mobilerun`）：以 Portal 伴隨 App 加無障礙服務控制 Android；結合無障礙樹與截圖，另有 `--vision`、`--vision-only`、`--reasoning`（manager-executor 規劃）、`--steps` 步數上限、tracing；需要 ADB 或 Portal [S1]。注意：它是從電腦經 ADB 控制手機，不是嵌入手機 App 的 SDK。
- **mobile-use**（Minitap）：LangGraph 多 agent；依賴無障礙樹，遊戲因為沒有無障礙資料而效果差；從電腦經 USB／emulator 操作 [S3]。其論文稱 AndroidWorld 116 題 pass@3 為 100%、pass^3 為 94.0%、平均成功率 98.0%；拿掉任務拆解降低 26.1 個百分點；只有決策 agent 需要前沿模型 [S3a]。這些是作者自報的成績，且 pass@3（三次試一次過）與 pass^3（三次都過）差距顯示穩定性仍有落差。
- **AutoDroid**：以 LLM 搭配自動動態分析取得的 App 知識；在 158 題基準上動作準確率 90.9%、任務成功率 71.3%；支援 GPT-4、GPT-3.5 與裝置端 Vicuna [S5]。
- **共通觀察**：以上除 AutoDroid 的裝置端 Vicuna 實驗外，主要都是「電腦端執行 agent、經 ADB 操控手機」的架構，且大多以 Python 為主；沒有找到「迴圈與工具都跑在 Host App 行程內」的開源 SDK（只依本次查到的來源；窮舉性未確認）。這正是 Inquiry 的空位，但也意味著沒有現成設計可抄「嵌入式、權限與生命週期」那部分。

### 2. 畫面表示與成功率

- **無障礙樹**：Android 官方文件說無障礙樹是畫面的階層式表示，由 `AccessibilityNodeInfo` 組成；服務需宣告 `canRetrieveWindowContent` 才能讀取 [S9]。Mobilerun、mobile-use 以它為主 [S1][S3]。
- **截圖**：AppAgent 以截圖為主 [S4]；Mobilerun 提供截圖並用、截圖單獨模式（給沒有無障礙資訊的 App）[S1]。
- **兩者並用**是 Mobilerun 的預設建議 [S1]。我沒有找到一篇一手論文直接比較「樹 vs 截圖 vs 並用」的成功率，故此比較**未確認**；上述建議是依各框架自己的設計選擇推得。
- **成功率**：AndroidWorld 原論文：116 個程式化任務、20 個真實 App，最佳基線 30.6%，人類 80% [S2][S2a]。之後的自報成績跳升很快（mobile-use 自報 98%）[S3a]；第三方彙整頁的數字互相不一致，且沒有持續維護、可驗證的公開排行榜（二手彙整，**未確認**）。結論：成功率高度依賴基準與重試規則，不能直接當產品承諾。
- **失敗模式**（一手來源明說的）：
  - 模型誤以為動作成功 [S12]
  - 點擊落在小目標外、座標縮放錯誤 [S12]
  - 下拉選單與捲軸難操作 [S12]
  - 沒有無障礙資訊的畫面（遊戲）[S3]
  - 文件不足時行為不保證 [S4]
  - 重複失敗迴圈 [S3a]

### 3. 通用 harness SDK 的核心概念

| 概念 | Claude Agent SDK | OpenAI Agents SDK | 搬到手機？ |
|---|---|---|---|
| 迴圈 | 提示 → 評估 → 工具 → 回灌 → 直到無工具呼叫；`max_turns`、`max_budget_usd`；結果子類型含 `error_max_turns` [S10] | 內建迴圈，跑到任務完成 [S14] | 搬。必備 |
| 工具註冊 | 內建工具、自訂工具、MCP；唯讀工具可平行，改動狀態的工具序列執行 [S10] | 函式轉工具、自動 schema、Pydantic 驗證、可用 MCP [S14] | 搬。對應 Host Tool；序列執行規則直接適用（UI 操作必須序列） |
| 權限／核准 | 六步評估：hooks → deny → ask → mode → allow → `canUseTool`；模式有 default／acceptEdits／plan／dontAsk／auto／bypass [S11] | `needs_approval`；暫停後以 `RunState` 序列化並恢復；提醒核准不保證只執行一次，建議對重大動作用 idempotency key [S15] | 搬「核准回呼」與「deny 優先」與「可暫停恢復」；不搬 acceptEdits／plan 等程式碼編輯用模式。idempotency 提醒對下單、送訊息特別重要 |
| 串流事件 | `SystemMessage`／`AssistantMessage`／`UserMessage`／`StreamEvent`／`ResultMessage` [S10] | 串流與 tracing（細節未讀）[S14] | 搬。事件流是 Host App 畫 UI 的基礎 |
| 取消 | 結果子類型含 `error_during_execution`（例如被取消的請求）[S10]；細部取消 API 未逐項確認 | 未確認 | 搬並明確定義語意 |
| Session／記憶 | session ID、resume、fork；可接自訂 session store [S10] | 多種 Session 後端、limit、compaction wrapper、加密包裝 [S16] | 搬 resume；不搬 fork、多後端 |
| Context 壓縮 | 接近門檻自動摘要，發出 `compact_boundary`；持久規則放 CLAUDE.md 因為每次請求重新注入；`PreCompact` hook [S10] | `OpenAIResponsesCompactionSession`；自動壓縮可能延遲串流 [S16] | 搬概念：摘要時保留任務目標與已完成子目標；持久規則（例如安全政策）應在系統提示，不能只放在最初訊息，因為壓縮可能丟失 [S10] |
| Subagent | 獨立 context、平行、工具限制；只回傳最終訊息；可有深度、並行、花費上限 [S13] | handoff／agents-as-tools [S14] | 暫不搬（理由見結論） |
| Hooks | `PreToolUse`／`PostToolUse` 等，跑在應用行程、不佔 context，可否決 [S10][S11] | Guardrails 平行驗證 [S14] | 搬「工具前攔截點」，作為安全政策與稽核的掛載處 |

### 4. 平台方的做法與開放程度

- **Google／Android**：
  - **AppFunctions**：實驗性預覽，Android 16 以上；App 透過 Jetpack 函式庫與註解宣告函式，OS 建立索引，呼叫端以 `AppFunctionManager` 發現並執行；呼叫其他 App 的函式需要 `EXECUTE_APP_FUNCTIONS`，而文件明說「只授予被授權的系統助理」，一般第三方 agent 只能呼叫自己 package 內的函式 [S6]。
  - **UI 自動化框架**：Google 官方部落格說正在開發「讓 agent 與助理對使用者已安裝 App 執行通用任務」的框架，初期是 Gemini app 的 beta，限於 Galaxy S26 與部分 Pixel 10、美國與韓國、精選的外送／雜貨／叫車類 App；Android 17 打算擴大；細節「今年稍後」再公布 [S7]。第三方是否能使用此框架：**未確認**，官方尚未公布。
  - **Gemini screen automation**（使用者面）：在「裝置上的虛擬手機環境」中操作；每個 App 需授權；可檢視進度、停止、（部分機型）接手；密碼與付款時暫停；承認可能點錯、可能誤下單、可能被 prompt injection，且防護不保證 [S7a]。
- **Apple**：App Intents 是 Apple 讓 App 對系統暴露動作的框架，但我抓取的 Apple 官方頁面沒有渲染出內容，我沒有取得一手資料；關於「第三方 agent 是否能呼叫 App Intents」**未確認**。Inquiry 僅針對 Android，此項不影響 v1。
- **Samsung**：只查到它與 Google 在 Galaxy S26 上合作推出上述功能的說法出自 Google 官方部落格 [S7]；Samsung 自家對第三方的開放程度**未確認**。
- **含意**：平台方正把「結構化函式（AppFunctions）」當首選、「UI 自動化」當後備，而且兩者目前都不對一般第三方開放。這支持 Inquiry 的定位：在 Host App 行程內自帶迴圈，用 Host Tool 與（Target App 自己公開的）Intent／API 加上 User 授權的無障礙 UI Operation。

### 5. 使用者授權與安全

- **Google Play 政策（對 UI Operation 影響最大）**：`AccessibilityService` API 受限；只有以身心障礙輔助為主要目的的服務可宣告 `isAccessibilityTool`；自動化工具、助理等不符資格；「自行啟動、規劃並執行行動或決策的自主 App」被禁止，僅「依固定、人定腳本的決定性規則自動化」允許；經驗證的無障礙工具在符合核心目的時才可用自主功能；非無障礙工具的 App 還需要 App 內顯著揭露與明確同意，並在 Play Console 提交宣告與影片 [S17]。
  - **對 Inquiry 的含意**：LLM 驅動的 UI Operation 在 Play 上架很可能違反此政策，除非 Host App 本身是合格的無障礙工具。這是 v1 最大的發佈風險，必須在後續票中決策（例如：UI Operation 是否預設關閉、是否只支援側載或企業發佈、是否以 Host Tool 與 App Integration 為上架主路徑）。此為政策文字的字面解讀，實際審核結果**未確認**。
- **Prompt injection**：
  - Claude Computer Use 文件：模型可能遵從網頁或圖片中的指令；Anthropic 訓練模型抗注入並加上掃描截圖的分類器；建議隔離敏感資料、限制網域、對重大動作要人確認 [S12]。
  - GhostEI-Bench（arXiv 2510.20333）：在 Android 模擬器中注入欺騙性覆蓋層與偽造通知；摘要稱現有模型「系統性地無法感知與推理被操縱的 UI」，未在摘要給數字 [S18]。搜尋結果稱受測對象含 Mobile-Agent-v2、AppAgent、UI-TARS（搜尋摘要，**未在論文逐字核對**）。
  - 「Not an A11y」（arXiv 2608.08939）：無障礙樹中的 metadata 未經淨化，agent 框架把這些被動環境文字當成可信指令；MobileRun＋Gemma4:31B 攻擊成功率 0.822，Mobile-Use＋Qwen3.6:35B 為 0.150，仍有 context drift 與未授權動作；建議零信任輸入驗證、專用安全 agent、嚴格的 context 隔離 [S19]。
  - 其他：MobileWorldSafety（2608.17659）、MobileProbe（2611.16693）、MIRAGE（2605.28116）等同類論文存在（僅看過搜尋摘要，**未讀全文**）[S20]。
  - **含意**：用無障礙樹當畫面表示有一個獨有的風險面：任何 Target App 都可以把隱藏文字塞進節點。Harness 應把畫面內容標為不可信，並在高風險工具上強制核准。
- **核准與暫停**：OpenAI Agents SDK 的暫停／恢復模型很適合手機：App 在背景時暫停、等 User 回到前景核准 [S15]；但狀態含敏感資料且不驗證完整性，需要保護 [S15][S16]。

### 6. 與 Inquiry 詞彙的對照

- Host Tool ↔ Claude 自訂工具、OpenAI function tools、AppFunctions [S10][S14][S6]
- App Integration ↔ AppFunctions（對自己 App）；對 Target App 則是 Intent 或其公開 API（本調查未深入）
- UI Operation ↔ Mobilerun、mobile-use、AppAgent 的核心；受 Play 政策限制 [S1][S3][S4][S17]
- Screen Takeover ↔ Gemini 刻意改在「虛擬手機環境」操作以避免搶螢幕 [S7a]；Inquiry 若在實體前景操作 Target App，必然 Screen Takeover，需要明確的使用者提示與停止機制。Gemini 的虛擬環境細節（是否為虛擬顯示器）官方頁面未說明（**未確認**）。

---

## 未確認與後續建議

1. 「無障礙樹 vs 截圖 vs 並用」的一手對照實驗成績：未找到。建議作為後續小型實測票。
2. 第三方能否使用 Google 的 UI 自動化框架或 AppFunctions 的跨 App 呼叫：官方稱稍後公布 [S6][S7]。
3. Play 政策對「Host App 內嵌 LLM 驅動無障礙操作」的實際審核結果：需要決策票。
4. Apple App Intents 與 Samsung 對第三方 agent 的開放程度：一手資料未取得。
5. 取消（cancel）在 Claude／OpenAI SDK 的 API 細節：未逐項讀；實作前再查。
6. 本機小模型（裝置端）可行性：只有 AutoDroid 的 Vicuna 實驗 [S5]，未深入。

---

## 來源

- [S1] Mobilerun（原 DroidRun）README：https://github.com/droidrun/droidrun
- [S2] AndroidWorld 論文摘要：https://arxiv.org/abs/2405.14573
- [S2a] AndroidWorld 全文（30.6% vs 人類 80.0% 的段落，出自搜尋摘要引用此頁）：https://arxiv.org/html/2405.14573
- [S3] mobile-use README：https://github.com/minitap-ai/mobile-use
- [S3a] mobile-use 論文：https://arxiv.org/abs/2602.07787
- [S4] AppAgent README：https://github.com/mnotgod96/AppAgent
- [S4a] AppAgent 論文：https://arxiv.org/abs/2312.13771
- [S5] AutoDroid 論文：https://arxiv.org/abs/2308.15272
- [S6] Android AppFunctions 官方文件：https://developer.android.com/ai/appfunctions
- [S7] Android Developers Blog「The Intelligent OS」（2026-02-25）：https://developer.android.com/blog/posts/the-intelligent-os-making-ai-agents-more-helpful-for-android-apps
- [S7a] Google Gemini 說明頁（screen automation）：https://support.google.com/gemini/answer/16940971
- [S8] Mobile-Agent 系列 README：https://github.com/X-PLUG/MobileAgent
- [S8a] Mobile-Agent-v2 論文：https://arxiv.org/abs/2406.01014
- [S9] Android 無障礙服務官方指南：https://developer.android.com/guide/topics/ui/accessibility/service
- [S10] Claude Agent SDK 概覽與 agent loop：https://code.claude.com/docs/en/agent-sdk/overview 、https://code.claude.com/docs/en/agent-sdk/agent-loop
- [S11] Claude Agent SDK 權限：https://code.claude.com/docs/en/agent-sdk/permissions
- [S12] Claude computer use tool 文件：https://platform.claude.com/docs/en/agents-and-tools/tool-use/computer-use-tool
- [S13] Claude Agent SDK subagents：https://code.claude.com/docs/en/agent-sdk/subagents
- [S14] OpenAI Agents SDK：https://openai.github.io/openai-agents-python/
- [S15] OpenAI Agents SDK human-in-the-loop：https://openai.github.io/openai-agents-python/human_in_the_loop/
- [S16] OpenAI Agents SDK sessions：https://openai.github.io/openai-agents-python/sessions/
- [S17] Google Play AccessibilityService 政策：https://support.google.com/googleplay/android-developer/answer/10964491
- [S18] GhostEI-Bench：https://arxiv.org/abs/2510.20333
- [S19] Not an A11y：https://arxiv.org/abs/2608.08939
- [S20] 其他注入論文（僅搜尋摘要）：https://arxiv.org/abs/2608.17659 、https://arxiv.org/abs/2611.16693 、https://arxiv.org/abs/2605.28116
- 另：Android in the Zoo（CoAT，未用於結論）：https://arxiv.org/abs/2403.02713
