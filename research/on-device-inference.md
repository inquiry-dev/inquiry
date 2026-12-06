# 手機本機模型推論與工具呼叫的現況

調查日期：2026-12-07。對應票：inquiry-dev/inquiry-planning#5。

所有事實都出自一手來源（Google 官方文件與部落格、模型卡、各專案官方 repo、廠商定價頁），每項主張後附來源編號，編號對應文末「來源」。官方頁面多半沒有寫發布日期，能確認日期的才標日期；其餘標「未標日期」。無法確認的內容標「未確認」。

## 結論

**本機模型目前不適合當第一版的預設。** 建議第一版以雲端模型為預設，本機模型當作選配或後續階段；理由與最低條件如下。

1. **最成熟的本機路徑（Gemini Nano via AICore／ML Kit）有三個與 Inquiry 衝突的硬限制。**
   - 只能在前景呼叫：App 在背景（含前景服務但 UI 在背景）呼叫會丟 `BACKGROUND_USE_BLOCKED` [1]。Inquiry 的 UI Operation 與 Screen Takeover 會把 Target App 帶到前景，Host App 就不再是前景，agent 迴圈可能在最需要推論的時候被擋。
   - 工具呼叫仍是 Preview：`AgentRunner`（`genai-agent`）明講「preview、無 SLA、無棄用政策、可能不相容地變更」，且要求裝置的 Google 帳號加入 AICore Developer Preview [2]。Prompt API 本身是 Beta [3]。
   - 官方自己承認工具選擇與參數可能出錯，並建議複雜情境改走雲端混合架構 [2]；文件也要求把工具集縮小，因為「大工具集會讓本機模型更容易出錯並吃掉 context」[4]。
2. **自帶模型（LiteRT-LM 跑 Gemma 4）能繞開前景限制，也有原生 tool calling，但要自己扛成本。** LiteRT-LM 已標為 production-ready，Kotlin API 穩定，支援 `@Tool` 註解與自動工具呼叫 [5][6]。代價是：模型檔 2.58 GB（E2B）至 3.65 GB（E4B）要自己下載與管理 [7]；E4B 在 Galaxy S26 Ultra 的 GPU 上 decode 約 22 tok/s、CPU 約 18 tok/s，E2B 約 52／47 tok/s [7]；沒有任何一手來源給出 Gemma 4 E2B／E4B 的 tool calling 準確度（BFCL 之類），只有 E4B 的 Tau2 平均 42.2% [8]。
3. **最小模型（FunctionGemma 270M）可行但只適合窄領域。** 未微調時 BFCL Simple 61.6、Parallel 39 [9]；Google 自己的 Mobile Actions 測試中，基底 58%、微調後 85% [10]。這代表要拿它當通用 agent 的工具選擇器不夠可靠，需要針對 Inquiry 的工具集微調。
4. **混合（本機優先、雲端備援）有官方做法，但目前只涵蓋單輪文字／結構化輸出，不含工具。** Firebase AI Logic Hybrid 是 Experimental，on-device 不支援多輪對話與 function calling，且這兩者**不會**自動 fallback 到雲端，官方建議這類請求直接用 `ONLY_IN_CLOUD` [11]。

**若要讓本機模型進入預設，最低需要同時滿足：**

- 裝置：在支援 Gemini Nano 4 的機型上（官方列出的清單含 Pixel 10／11、Galaxy S25／S26 系列等 [12]），或自帶模型時，有能跑 E2B 的 GPU（以 S26 Ultra 為參照，峰值 CPU 記憶體 676 MB 至 1733 MB [7]）。
- 平台：`AgentRunner` 或 Prompt API 的 tool calling 離開 Preview／Beta（目前無日期，未確認何時）；或自帶 LiteRT-LM 並自行承擔模型分發。
- 前景問題解掉：agent 迴圈要在 Target App 在前景時仍能推論。AICore 路徑目前辦不到 [1]；自帶 LiteRT-LM 的情況，官方文件沒有寫背景執行限制，**未確認**，需要實測。
- 品質：用 Inquiry 自己的工具集與任務集量測 tool calling 成功率，並與雲端基準比較；目前沒有可引用的公開數字。
- 工具集縮到很小，並對有副作用的動作加人工確認 [4]。

**建議的產品形態**：預設走雲端模型；本機模型作為「離線／隱私模式」或雲端不可用時的降級選項，初期只開放小工具集的簡單 Task。上述混合機制要自建路由（Firebase 的混合 API 不含工具 [11]，官方也列出自訂路由這條路 [13]）。

## 一、可用的本機推論方案

| 方案 | 第三方 App 可用 | 模型 | 工具呼叫／結構化輸出 | 狀態 |
|---|---|---|---|---|
| Gemini Nano via AICore，ML Kit GenAI Prompt API | 可以，`com.google.mlkit:genai-prompt` [3] | 系統提供的 Gemini Nano 2／3／4（Nano 4 以 Gemma 4 為基礎）[12][14] | Prompt API 有結構化輸出與工具宣告；`AgentRunner` 跑多步工具迴圈 [15] | Prompt API Beta [3]；Agent Preview [2] |
| LiteRT-LM（取代 MediaPipe LLM Inference） | 可以，Maven `litertlm-android` [6] | Gemma（含 Gemma 4 E2B／E4B、3n）、Llama、Phi-4、Qwen 等 [5] | `@Tool`／`OpenApiTool`，自動工具呼叫；官方宣稱有 constrained decoding [5][6][16] | 「production-ready」，Kotlin／Python／C++ Stable [5] |
| MediaPipe LLM Inference | 可以 | `.task` 模型 | 無（見下）| 官方文件稱 maintenance-only，新功能去 LiteRT-LM [17] |
| llama.cpp | 可以，有 `examples/llama.android` 與 NDK 編譯說明 [18] | GGUF 模型 | `llama-server` 的 `--jinja` 支援 OpenAI 風格 function calling，依模型範本而定；通用處理器較省效率；KV cache 量化過度會嚴重降低工具呼叫品質 [19] | 開源；Android 效能與 GPU／NPU 後端文件未涵蓋，**未確認** |
| ONNX Runtime GenAI | 文件未列 Android 為支援平台，**未確認** | Phi、DeepSeek-R1-Distill 等 | 文件提到聊天範本與工具呼叫用的結構化輸出，但未明說 constrained decoding [20] | `generate()` API 為 Preview [20] |

說明：

- Gemini Nano 的裝置清單分三代：Nano 2（POCO X7 Pro、Xiaomi 15 等）、Nano 3（Pixel 9 系列等）、Nano 4（Pixel 10／11、Galaxy S25／S26、多家 Honor／OPPO／vivo／Motorola／OnePlus 機型）；可用 `getBaseModelName()` 查版本，不同版本對同一提示輸出可能不同 [12]。
- Gemini Nano 已在超過 1.4 億台裝置上提供（Google 於 2026-04-02 的說法）[14]。
- 不支援解鎖 bootloader 的裝置；`UNAVAILABLE` 代表裝置不支援或尚未取得設定 [21]。
- LiteRT-LM 在 Android 支援 CPU、GPU、NPU；GPU 需在 manifest 宣告 `libvndksupport.so` 與 `libOpenCL.so`；`engine.initialize()` 可能要約 10 秒 [6]。官方 Android 頁沒有寫最低 Android 版本與裝置規格 [6]。
- MediaPipe LLM Inference 的結論來自搜尋結果對官方頁面的摘錄；我沒有直接抓到該頁全文，因此「maintenance-only」這項請以 [17] 原頁確認。
- 廠牌自帶方案（Samsung、Qualcomm 等的專屬 SDK）：本次未找到可引用的一手文件，**未確認**。

## 二、Tool calling 與結構化輸出的支援度與可靠度

**Gemini Nano（ML Kit）**

- 工具以 Android AppFunctions 宣告（`@AppFunctionDeclaration`），用 KDoc 當參數說明；`Agent.Builder.enableAppFunctions(true)` 自動探索；回傳值限基本型別或 `@AppFunctionSerializable` 資料類別 [4]。
- 官方警語：Gemini Nano 不強制嚴格 schema，近似但不相符的名稱可能對不上；工具集要小；回傳 payload 要精簡 [4]。
- `AgentRunner` 預設 `maxTurns` 為 10 [2]；官方明說「工具選擇與參數可能不正確」[2]。
- Prompt API 的 token 上限通常約 4,000（輸入加輸出）；官方建議避免超過 4K token 的長輸出情境 [21]。
- Gemma 4（Gemini Nano 4 預覽）的工具呼叫、結構化輸出、系統提示、thinking 模式，官方在 2026-04-02 的說法是「預覽期間規劃加入 Prompt API」，未給時程 [14][22]。後續文件（[3][15]）已列出結構化輸出與 Agent API，但哪些功能在哪一版 Nano 上可用，頁面沒有逐項標明，**未確認**。

**Gemma 4／LiteRT-LM**

- Gemma 4 模型卡與發布文宣稱原生支援 function calling、結構化 JSON 輸出、系統指示 [8][23]。E4B 的 Tau2 三項平均 42.2%；模型卡沒有報告 BFCL [8]。
- LiteRT-LM 自動工具呼叫為預設，可關閉改為自行執行工具；工具模型需具備工具能力（文件以 FunctionGemma 為例）[6]。官方部落格稱 LiteRT-LM 提供 constrained decoding，以產生結構化可預測的輸出 [16]；LiteRT-LM 的 repo 首頁沒有說明此功能 [5]，細節**未確認**。
- 部落格示範的 Agent Skills 在 GPU 上處理 4,000 輸入 token（2 個 skill）「少於 3 秒」[16]。

**FunctionGemma 270M**

- 以 Gemma 3 270M 為基礎，專做 function calling，上下文 32K；模型卡的 BFCL 數字：Simple 61.6、Multiple 63.5、Parallel 39、Parallel Multiple 29.5、Live Simple 36.2、Live Multiple 25.7 [9]。
- 官方定位是「用來針對特定工具集微調」，不適合直接對話；僅以英文評估 [9]。Mobile Actions：基底 58%、微調後 85%（DeepMind 模型頁）[10]。
- 在 Pixel 7 Pro CPU 上，Mobile Actions 示範為 prefill 1,916 tok/s、decode 142 tok/s（2026-02-26）[24]。

**llama.cpp**：工具呼叫品質依模型範本而定；Llama 3.x、Hermes、Qwen 2.5、Mistral Nemo 等有原生處理器；範本不認得時走 Generic，較費 token 且效率較差；並警告 `-ctk q4_0` 這類激進 KV cache 量化會大幅傷害工具呼叫 [19]。

**整體判斷**：沒有任何一手來源公布「本機模型在多步工具迴圈上的成功率」。能引用的只有單步呼叫的 BFCL（FunctionGemma）、Tau2（Gemma 4 E4B）與 Google 自己的警語。這是第一版不宜預設本機的核心原因之一。

## 三、裝置需求、速度、耗電、模型大小

**速度與記憶體（LiteRT-LM 官方基準，Galaxy S26 Ultra，未標日期）[7]**

| 模型（檔案大小）| 後端 | Prefill tok/s | Decode tok/s | TTFT 秒 | 峰值 CPU 記憶體 MB |
|---|---|---|---|---|
| Gemma-4-E2B（2.58 GB）| CPU | 557 | 47 | 1.8 | 1733 |
| Gemma-4-E2B | GPU | 3808 | 52 | 0.3 | 676 |
| Gemma-4-E4B（3.65 GB）| CPU | 195 | 18 | 5.3 | 3283 |
| Gemma-4-E4B | GPU | 1293 | 22 | 0.8 | 710 |

- MTP（multi-token prediction）在手機 GPU 最高可加速 decode 2.2 倍、手機 CPU 最高 1.5 倍 [7]。
- 發布文稱 E2B「在某些裝置上記憶體低於 1.5 GB」，靠 2-bit／4-bit 權重與 memory-mapped per-layer embeddings [16]。
- 該頁沒有 NPU 數字，也沒有 context 長度或 function calling 的備註 [7]。Qualcomm Dragonwing IQ8 的 NPU 數字（prefill 3,700、decode 31 tok/s）屬 IoT 板，不是手機 [16]。
- 只有一款旗艦機的數據；中階機表現**未確認**。

**Gemini Nano（AICore）**

- 模型由系統管理與更新，不占 App 的磁碟與記憶體預算 [25]；經 Private Compute Services 下載，AICore 本身沒有直接網路存取 [25]。
- 裝置設定、重置或 AICore 重置後，初始化可能要數分鐘到數小時 [21]；預覽模型首次推論可能要一分鐘 [26]。
- 每個 App 有推論配額：`BUSY`（需退避重試）與 `PER_APP_BATTERY_USE_QUOTA_EXCEEDED`（長時間耗電配額，不要迴圈重試，等 `retryDelay` 或一小時）[1]。配額是 per-app，agent 迴圈連續多輪推論很容易撞到，實際門檻**未確認**。
- 耗電：Google 稱 Gemma 4 基底的 Nano 4 比上一版「最高快 4 倍、最多省 60% 電」[14]，這是相對上一代的行銷數字，沒有絕對耗電或發熱數據。發熱與長時間降頻的一手資料**未確認**。

**RAM 需求**：官方文件沒有給出 Android 的最低 RAM 或 SoC 規格 [6][12]；唯一可引用的是上表的峰值記憶體。

## 四、與雲端模型比較

| 面向 | 本機 | 雲端 |
|---|---|---|
| 能力 | Gemini Nano 官方自稱適合聚焦任務，大型知識庫或複雜多 agent 要走混合 [2]；Gemma 4 E4B Tau2 平均 42.2% [8] | 同一份 Tau2 的雲端模型對照數字：**未確認**（本次未找到同表對照的一手資料）|
| context | Prompt API 約 4,000 token [21]；Gemma 4 經 LiteRT-LM 可到 128K [16]；Firebase 混合上限 4,000 token [11] | Claude 4.6 以上（Haiku 5.5 除外）全 1M context 標準價 [27] |
| 延遲 | E2B GPU：TTFT 0.3 秒、decode 約 52 tok/s（S26 Ultra）[7]；E4B 約 22 tok/s [7] | 未在本次取得一手延遲數字，**未確認** |
| 成本 | 推論無 API 費；自帶模型要付下載頻寬與儲存，AICore 路徑由系統分發 [25] | Claude Haiku 5.5：輸入 $0.10／輸出 $0.50 每百萬 token（提示 10 萬 token 以內）；Sonnet 5.5：$2／$10 [27]。Gemini 3.8 Flash：$0.75／$3.75，2027-01-01 起漲為 $1.50／$7.50；Gemini 2.5 Flash-Lite：$0.10／$0.40 [28]。價格為 2026-12-07 讀到的標價 |
| 隱私 | 資料不離開裝置；AICore 隔離每次請求且不留存輸入輸出 [25] | 需傳到雲端；Claude 可選 US-only 推論（1.1 倍價）[27] |
| 離線 | 可離線 | 不可 |

雲端工具呼叫的額外開銷：以 Claude 為例，每次帶工具會多約 286 個系統提示 token（Haiku 5.5／Sonnet 5.5）[27]。

## 五、業界的混合做法

- Google 官方的混合推論頁：Firebase AI Logic Hybrid API 提供 `PREFER_ON_DEVICE`、`PREFER_IN_CLOUD`、`ONLY_ON_DEVICE`、`ONLY_IN_CLOUD` 四種模式；也可自訂路由，依網路延遲、電量與處理器負載、查詢複雜度決定 [13]。
- 使用自訂路由的實例：Gboard 的校對與改寫、Kakao Mobility 的收件資訊擷取 [13]。這些都是單輪文字任務，不是工具迴圈。
- Firebase 混合的限制（Experimental，無 SLA）：on-device 只支援單輪文字生成與單張 Bitmap、結構化輸出；不支援多輪對話與工具，且這兩項**不會**自動降級到雲端；請求超過 4,000 token 不支援；只在前景；只驗證過英文與韓文；建議輸出不超過約 256 token；on-device 模型不會在請求時自動下載，要提早下載 [11]。
- 本次沒有找到「本機優先、雲端備援且含多步工具迴圈」的一手案例。**未確認**是否存在。

## 六、對 Inquiry 的含意

- Inquiry 的 Harness 本來就在手機上跑 agent 迴圈；「迴圈在本機」與「模型在本機」是兩件事。迴圈與工具留在本機、模型走雲端，不受上述本機模型限制，也符合 Harness 的定義。
- Screen Takeover 會把 Target App 帶到前景。AICore 路徑禁止背景呼叫 [1]，這與 UI Operation 的流程直接衝突；若採本機 Gemini Nano，要能在每輪推論時回到前景或改採其他方案。這一點需要實測確認實際行為（尤其 Host App 以前景服務執行時）。
- 本機模型做 App Integration／Host Tool 這類小工具集最有機會：官方也建議保持小的動作空間 [4]。UI Operation 需要吃 accessibility 樹或螢幕內容，context 大且工具多，是本機模型最吃力的部分；是否可行**未確認**，需要自己的評測。
- Gemini Nano 4 的實機：官方 2026-04 說「今年稍後在新旗艦機上推出」[14]，到 2026-12 的 ML Kit 頁面已列出 Nano 4 機型清單 [12]，但這份清單是否代表 Prompt API／Agent 功能全面可用，頁面沒有說明。

## 七、尚未確認、建議後續驗證

1. LiteRT-LM 在背景或 Target App 在前景時，Host App 行程內推論是否受系統限制（官方文件未寫）。
2. Gemma 4 E2B／E4B 與 Gemini Nano 4 在自家工具集上的多步工具呼叫成功率，以及與雲端模型的同表對照。
3. 長時間連續推論的耗電、發熱與降頻（一手資料缺）。
4. 中低階機型（4–8 GB RAM）的實際可行性。
5. `AgentRunner`、Prompt API 的 tool calling 何時離開 Preview／Beta；AICore 配額的實際數字。
6. llama.cpp 與 ONNX Runtime GenAI 在 Android 手機上的 GPU／NPU 效能與工具呼叫成功率。
7. 廠牌自帶方案（Samsung、Qualcomm 等）。
8. MediaPipe LLM Inference 的 maintenance-only 說明請直接以官方頁確認。

## 來源

[1] ML Kit GenAI 總覽（前景限制、配額、裝置清單、Nano 版本）：https://developers.google.com/ml-kit/genai
[2] Agentic workflows（AgentRunner，Preview、maxTurns、可靠度警語、混合建議）：https://developers.google.com/ml-kit/genai/agent/android 與 https://developers.google.com/ml-kit/genai/agent/android.md.txt
[3] Prompt API（Beta、結構化輸出）：https://developers.google.com/ml-kit/genai/prompt/android
[4] Define tools（AppFunctions、小工具集、嚴格 schema 警語、人工確認）：https://developers.google.com/ml-kit/genai/agent/android/define-tools.md.txt
[5] LiteRT-LM 官方 repo（平台、模型、Stable 狀態、Apache-2.0）：https://github.com/google-ai-edge/LiteRT-LM
[6] LiteRT-LM Android 指南（後端、Tool Use API、限制）：https://developers.google.com/edge/litert-lm/android
[7] LiteRT-LM 的 Gemma 4 頁（模型大小與基準數字）：https://developers.google.com/edge/litert-lm/models/gemma-4
[8] Gemma 4 E4B 模型卡（Hugging Face，google/gemma-4-E4B-it）：https://huggingface.co/google/gemma-4-E4B-it
[9] FunctionGemma 270M 模型卡（Hugging Face，google/functiongemma-270m-it）：https://huggingface.co/google/functiongemma-270m-it
[10] FunctionGemma 發布文（Mobile Actions 58%→85% 出自 DeepMind 模型頁，經搜尋摘要取得，原頁未直接讀取）：https://blog.google/technology/developers/functiongemma/ 與 https://deepmind.google/models/gemma/functiongemma/
[11] Firebase AI Logic 混合 on-device 推論（Experimental、限制）：https://firebase.google.com/docs/ai-logic/hybrid/android/get-started
[12] ML Kit GenAI 總覽的裝置支援段落（同 [1]）：https://developers.google.com/ml-kit/genai
[13] Android 混合推論（四種模式、自訂路由、Gboard 與 Kakao Mobility）：https://developer.android.com/ai/hybrid
[14] Android Developers 部落格，2026-04-02，Gemma 4 與 Gemini Nano 4：https://developer.android.com/blog/posts/gemma-4-the-new-standard-for-local-agentic-intelligence-on-android
[15] Gemini Nano on Android 總覽：https://developer.android.com/ai/gemini-nano
[16] Google Developers 部落格，2026-04-02，Gemma 4 邊緣端：https://developers.googleblog.com/bring-state-of-the-art-agentic-skills-to-the-edge-with-gemma-4/
[17] MediaPipe LLM Inference 指南（maintenance-only 說明，僅經搜尋摘要）：https://developers.google.com/edge/mediapipe/solutions/genai/llm_inference
[18] llama.cpp Android 說明：https://github.com/ggml-org/llama.cpp/blob/master/docs/android.md
[19] llama.cpp function calling 說明：https://github.com/ggml-org/llama.cpp/blob/master/docs/function-calling.md
[20] ONNX Runtime GenAI 文件：https://onnxruntime.ai/docs/genai/
[21] Prompt API 入門（token 上限、裝置需求、狀態檢查）：https://developers.google.com/ml-kit/genai/prompt/android/get-started.md.txt
[22] Android Developers 部落格，2026-04-02，AICore Developer Preview（Fast／Full 變體、功能規劃）：https://android-developers.googleblog.com/2026/03/AI-Core-Developer-Preview.html
[23] Gemma 4 發布文，2026-04-02：https://blog.google/innovation-and-ai/technology/developers-tools/gemma-4/
[24] Google Developers 部落格，2026-02-26，AI Edge Gallery 裝置端 function calling：https://developers.googleblog.com/on-device-function-calling-in-google-ai-edge-gallery/
[25] AICore 架構、隱私與模型分發：https://developer.android.com/ai/aicore
[26] AICore Developer Preview（加入方式與限制）：https://developers.google.com/ml-kit/genai/aicore-dev-preview
[27] Claude API 定價頁：https://platform.claude.com/docs/en/about-claude/pricing
[28] Gemini API 定價頁：https://aistudio.google.com/docs/pricing

備註：`ai.google.dev/gemma/...` 的部分頁面會 301 轉到 `gemma.ai`，該網域我無法確認屬於 Google，因此未採用，改以 Hugging Face 模型卡與 Google 部落格代替。
