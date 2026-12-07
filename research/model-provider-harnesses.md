# 其他 agent harness／LLM SDK 的可替換模型層

> Ticket: inquiry-dev/inquiry-planning#11
> 調查日期：2026-12-07。原始碼以當日各 repo 預設分支的 commit 為準（連結固定在該 commit）；官方文件網頁以當日內容為準。
> 本文只列事實與觀察到的做法，不做決定。標「**未驗證**」的項目沒有第一手來源佐證，或只看了部分原始碼。「沒找到」代表搜尋過但沒看到，不等於一定沒有。

## 先認幾個詞

- **模型層**：harness 裡負責「跟某個模型講話」的可抽換零件。
- **串流（streaming）**：模型一邊產生、一邊一段段送回來。
- **tool calling**：模型回傳「請執行某工具」的結構化要求，由 harness 執行後把結果送回。
- **結構化輸出**：要求模型照指定的 JSON 格式回答。
- **context window**：模型一次讀得進去的內容上限，以 token（約略是字詞片段）計。
- **OpenAI 相容**：很多廠商模仿 OpenAI 的 HTTP 介面，所以一份實作可以只換網址就接很多家。
- **BYOK**（bring your own key）：使用者自己提供 API 金鑰。
- **fallback**：主要模型失敗或不可用時，改用備用模型。

## 調查對象

| 代號 | 專案 | 性質 | commit |
|---|---|---|---|
| Koog | [JetBrains/koog](https://github.com/JetBrains/koog/tree/126417544610a68d2fce53e40af24bddab418253) | Kotlin Multiplatform agent 框架，支援 Android | `1264175` |
| ADK | [google/adk-kotlin](https://github.com/google/adk-kotlin/tree/93bad11cd090d4167a8fdbf8b65bb162fd1d2215)、[adk-python](https://github.com/google/adk-python/tree/c6e23e1e79444b4d6958646dc655c6af5ad2104c)、[adk-java](https://github.com/google/adk-java/tree/0239ff08a4f8e52500cecd47b91fe905b5444f26) | agent 框架；Kotlin 版支援 Android | `93bad11`／`c6e23e1`／`0239ff0` |
| Firebase | [firebase-android-sdk/ai-logic](https://github.com/firebase/firebase-android-sdk/tree/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic) | Android 用戶端 SDK | `f82c37e` |
| LiteRT-LM／ML Kit | [google-ai-edge/LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM/tree/03c9acd68df04111d6a93166ff58713faa897757)、[ML Kit GenAI](https://developers.google.com/ml-kit/genai) | 手機本機推論 | `03c9acd` |
| Vercel | [vercel/ai](https://github.com/vercel/ai/tree/768cd3ac4d4940cfe989a32d48dd3701d2ab835e) | TypeScript SDK | `768cd3a` |
| OpenAI Agents | [openai/openai-agents-python](https://github.com/openai/openai-agents-python/tree/7c8a356e462b141acbf0a1e65804a4dc88188d0b) | agent 框架 | `7c8a356` |
| Claude Agent SDK | [claude-agent-sdk-python](https://github.com/anthropics/claude-agent-sdk-python/tree/6a1d71ee3c28fb5d01bd4a8fe5e6fdcf41ba4981)、[文件](https://code.claude.com/docs/en/agent-sdk/overview) | agent harness | `6a1d71e` |
| Pydantic AI | [pydantic/pydantic-ai](https://github.com/pydantic/pydantic-ai/tree/db81a3f9b83c15120a202f648125db932f3e8309) | agent 框架 | `db81a3f` |
| LangChain4j | [langchain4j/langchain4j](https://github.com/langchain4j/langchain4j/tree/1201bbf7f02c20c71d7c98bfb4065e787a3aeec3) | Java LLM 函式庫（需 Java 17+） | `1201bbf` |
| LiteLLM | [BerriAI/litellm](https://github.com/BerriAI/litellm/tree/1b47d9144bc67f860599ef06f625506da8039ed3) | 統一介面函式庫＋代理伺服器 | `1b47d91` |
| opencode | [sst/opencode](https://github.com/sst/opencode/tree/b22c3fd34bb5b5bc3a510ec73f74383df08cae39) | 寫程式 agent，BYOK | `b22c3fd` |
| Cline | [cline/cline](https://github.com/cline/cline/tree/fa6a3452b84b64cf6b04c59aebdb42f1386c540a) | 寫程式 agent，BYOK | `fa6a345` |

沒調查：Spring AI、Continue、Apple Foundation Models、LangChain（Python）。

---

## 1. Koog

**抽象與命名**
- 兩層。下層是 `LLMClient`（一家廠商一個），上層是 `PromptExecutor`（負責挑 client、可包快取等）。
- [`LLMClientAPI`](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-clients/src/commonMain/kotlin/ai/koog/prompt/executor/clients/LLMClientAPI.kt)：`execute(prompt, model, tools): Message.Assistant`、`executeStreaming(...): Flow<StreamFrame>`、`moderate`、`models()`。串流與非串流是分開的兩個方法；`executeStreaming` 的預設實作直接丟 `Not implemented`。
- 模型本身是資料物件 [`LLModel(provider, id, capabilities, contextLength, maxOutputTokens)`](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-llm/src/commonMain/kotlin/ai/koog/prompt/llm/LLModel.kt)。

**附帶實作**
- 同一 repo 內：OpenAI（含 Azure）、Anthropic、Google、DeepSeek、OpenRouter、Bedrock（JVM）、Mistral、DashScope、Ollama、LiteRT（Android 本機）。見[clients 目錄](https://github.com/JetBrains/koog/tree/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-clients)與 [llm-providers.md](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/docs/docs/llm-providers.md)。
- 有共用基底 `AbstractOpenAILLMClient` 給 OpenAI 形狀的廠商。
- 本機 [`LiteRTLLMClient`](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-clients/prompt-executor-litert-client/src/androidMain/kotlin/ai/koog/prompt/executor/clients/litert/LiteRTLLMClient.kt)：只覆寫 `execute`，沒覆寫 `executeStreaming`。工具執行交給 Koog（`automaticToolCalling = false`）。同檔註解寫「tools 目前沒有轉給 session」，但 [session 程式](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-clients/prompt-executor-litert-client/src/androidMain/kotlin/ai/koog/prompt/executor/clients/litert/LiteRTLLMSession.kt)有轉換並註冊 tools，兩者不一致，實際行為**未驗證**。
- 路由：[`MultiLLMPromptExecutor`](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-model/src/commonMain/kotlin/ai/koog/prompt/executor/llms/MultiLLMPromptExecutor.kt) 的 `fallback` 只在「該 provider 沒有註冊 client」時生效（看 `resolveModel`），不是呼叫失敗後的備援。`RoutingLLMPromptExecutor` 提供 round-robin（輪流分配）。沒找到內建「本機優先、雲端備援」。

**預設**：沒有隱含預設模型；每次都要給 `LLModel` 與 client。

**金鑰與流量**：建構子吃 `apiKey` 字串；可改 `baseUrl`；可注入自訂 HTTP client。沒找到針對 App 內藏金鑰的官方指引（**未驗證**）。

**能力**
- [`LLMCapability`](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-llm/src/commonMain/kotlin/ai/koog/prompt/llm/LLMCapability.kt) 很細：Tools、ToolChoice、Vision.Image／Video、Audio、Document、Schema.JSON.Basic／Standard、PromptCaching、Thinking 等。由開發者或內建模型清單宣告；沒宣告就當不支援。
- 缺能力時：client 內 `requireCapability` 丟例外（[AbstractOpenAILLMClient](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client-base/src/commonMain/kotlin/ai/koog/prompt/executor/clients/openai/base/AbstractOpenAILLMClient.kt)）。例外：Chat Completions 的工具結果若含非文字，只記警告後忽略。
- 結構化輸出：有原生支援就用原生；解析失敗可選用另一個模型修 JSON（[structured-output.md](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/docs/docs/structured-output.md)）。
- token 用量放在回應的 `ResponseMetaInfo`。context 太長：agent 層提供[歷史壓縮](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/docs/docs/history-compression.md)。

**廠商專屬功能**：每家一個 `LLMParams` 子類別（例如 `AnthropicParams` 有 `thinking`、`cacheControl`），另有 `additionalProperties` 任意欄位。

**重試**：在模型層，用外包一層的 [`RetryingLLMClient`](https://github.com/JetBrains/koog/blob/126417544610a68d2fce53e40af24bddab418253/prompt/prompt-executor/prompt-executor-clients/src/commonMain/kotlin/ai/koog/prompt/executor/clients/retry/RetryingLLMClient.kt)（要自己包）。串流只在收到第一個 frame 之前重試。預設最多 3 次，靠錯誤訊息字串比對 429、5xx 等。連線 timeout 預設 900 秒。

## 2. Google ADK（Kotlin 為主）

**抽象與命名**
- Kotlin：[`interface Model`](https://github.com/google/adk-kotlin/blob/93bad11cd090d4167a8fdbf8b65bb162fd1d2215/core/src/commonMain/kotlin/com/google/adk/kt/models/Model.kt)：`name`、`capabilities`、`generateContent(request, stream: Boolean): Flow<LlmResponse>`、`connect()`（雙向即時連線，預設不支援）。一個方法用旗標切串流。
- Python 的 [`BaseLlm.generate_content_async(req, stream)`](https://github.com/google/adk-python/blob/c6e23e1e79444b4d6958646dc655c6af5ad2104c/src/google/adk/models/base_llm.py) 與 Java 的 `BaseLlm.generateContent(req, stream)` 同形狀。串流時中途是 `partial=True`，最後一筆是完整彙整。

**附帶實作**
- Kotlin [README](https://github.com/google/adk-kotlin/blob/93bad11cd090d4167a8fdbf8b65bb162fd1d2215/README.md)：Gemini、Firebase AI（雲端，Android）、LiteRT-LM（本機，有 tool calling）、ML Kit Gemini Nano（本機，beta，**沒有** tool calling）；`integrations/` 另有 Claude（JVM）、OpenAI Chat Completions（JVM／Android）、Spring AI。
- Python：Gemini、Anthropic、LiteLLM、Apigee、Gemma，另有 [`FallbackModel`](https://github.com/google/adk-python/blob/c6e23e1e79444b4d6958646dc655c6af5ad2104c/src/google/adk/models/_fallback_model.py)：只有指定 HTTP 狀態碼（預設含 429、503 等）才換下一個；已經吐出第一個回應後就不換。
- 本機＋雲端混合：README 的做法是組多個 agent，本機 agent 把難題委派給雲端 agent。Kotlin 版沒找到自動 fallback 模型。

**預設**：Python `LlmAgent` 內建預設 `gemini-3.5-flash`（[llm_agent.py](https://github.com/google/adk-python/blob/c6e23e1e79444b4d6958646dc655c6af5ad2104c/src/google/adk/agents/llm_agent.py)）。Kotlin 版是否有預設**未驗證**（API 是傳入 `Model` 物件）。

**金鑰與流量**
- Kotlin `Gemini`：`apiKey`（可從 `GOOGLE_API_KEY` 取）或 Vertex 憑證。
- Kotlin [`ChatCompletions`](https://github.com/google/adk-kotlin/blob/93bad11cd090d4167a8fdbf8b65bb162fd1d2215/integrations/openai/src/commonJvmAndroidMain/kotlin/com/google/adk/kt/models/openai/ChatCompletions.kt)：可給 `apiKeyProvider` 或 `headersProvider`，每次請求前呼叫；可改 base URL；一旦改了 base URL，就不會把環境變數的 `OPENAI_API_KEY` 送過去。
- README 稱 Firebase AI 是在 Android 上不內嵌 API 金鑰呼叫 Gemini 的建議方式。

**能力**
- [`LlmCapabilities`](https://github.com/google/adk-kotlin/blob/93bad11cd090d4167a8fdbf8b65bb162fd1d2215/core/src/commonMain/kotlin/com/google/adk/kt/models/LlmCapabilities.kt) 目前只有一項：`outputSchemaAndTools`。缺這項時 ADK **模擬**：多塞一個 `set_model_response` 工具讓模型用工具呼叫交答案。
- [ML Kit adapter](https://github.com/google/adk-kotlin/blob/93bad11cd090d4167a8fdbf8b65bb162fd1d2215/mlkit/src/main/kotlin/com/google/adk/kt/mlkit/GenaiPrompt.kt) **靜默降級**：`functionCall`／`functionResponse` 直接丟掉；多輪對話用 `[user]:` 文字標記模擬；thinking 的細部設定忽略。裝置不支援或模型下載中則丟 `IllegalStateException`。
- 用量在 `LlmResponse.usageMetadata`。

**廠商專屬功能**：請求與回應型別沿用 Gemini 的內容型別（thinking、context cache 等在其中）。

**重試**：Kotlin `Gemini` 用底層 GenAI SDK 的預設重試（要改得自己傳 `Client`）。Python `Gemini` 有 `retry_options`。

## 3. Firebase AI Logic（Android）

**抽象與命名**
- 對外是 `GenerativeModel`：`generateContent`、`generateContentStream`、`startChat`、`countTokens`。
- 內部有 `GenerativeModelProvider`，分 Cloud、OnDevice、Fallback 三種（[generativemodel/](https://github.com/firebase/firebase-android-sdk/tree/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic/firebase-ai/src/main/kotlin/com/google/firebase/ai/generativemodel)）。這是內部介面，開發者不能插入自己的廠商。

**附帶實作**
- 雲端只走 Google（Gemini Developer API 或 Agent Platform）；本機走 Gemini Nano（ML Kit）。
- 混合模式 [`InferenceMode`](https://github.com/firebase/firebase-android-sdk/blob/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic/firebase-ai/src/main/kotlin/com/google/firebase/ai/OnDeviceConfig.kt)：`PREFER_ON_DEVICE`、`PREFER_IN_CLOUD`、`ONLY_ON_DEVICE`、`ONLY_IN_CLOUD`。
  - `PREFER_ON_DEVICE`：本機丟出 Firebase AI 類例外就改走雲端。
  - `PREFER_IN_CLOUD`：**只有裝置離線**才改走本機；雲端回錯不會 fallback（[GenerativeModel.kt](https://github.com/firebase/firebase-android-sdk/blob/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic/firebase-ai/src/main/kotlin/com/google/firebase/ai/GenerativeModel.kt)）。
  - 串流一旦吐出資料就不再切換，避免兩個來源混在一起（[FallbackGenerativeModelProvider](https://github.com/firebase/firebase-android-sdk/blob/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic/firebase-ai/src/main/kotlin/com/google/firebase/ai/generativemodel/FallbackGenerativeModelProvider.kt)）。
  - 回應可得知來源 `InferenceSource`。
  - 混合功能官方標為 Experimental（[文件](https://firebase.google.com/docs/ai-logic/hybrid/android/get-started)）。

**預設**：要明確給 `modelName`。非 `gemini-` 開頭只記警告。

**金鑰與流量**（本次調查中行動端做法最完整的）
- Google 的代理服務夾在 App 與模型之間；Gemini API 金鑰留在伺服器，不打包進 App（[總覽](https://firebase.google.com/docs/ai-logic)）。App 送的是 Firebase 專案的 API key 加 `X-Android-Package`、`X-Android-Cert` 等標頭（[APIController](https://github.com/firebase/firebase-android-sdk/blob/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic/firebase-ai/src/main/kotlin/com/google/firebase/ai/common/APIController.kt)）。
- [App Check](https://firebase.google.com/docs/ai-logic/app-check)：用 Play Integrity 等證明「請求來自你的正版 App」。可開 limited-use token 做防重放（每個 token 只能用一次），`useLimitedUseAppCheckTokens` 預設 `false`。
- [每使用者速率限制](https://firebase.google.com/docs/ai-logic/quotas)，預設 100 RPM（每分鐘請求數）。
- [Server prompt templates](https://firebase.google.com/docs/ai-logic/server-prompt-templates/get-started)（Preview）：提示詞與設定存伺服器，App 只送樣板 ID 與參數。混合模式不支援。
- 公開 API 的 `RequestOptions` 只能調 timeout 與自動工具呼叫回合上限，沒有公開的 base URL 覆寫（`endpoint` 是 internal）。

**能力**
- 沒找到公開的「模型能力描述」物件。
- 本機缺能力（function calling、thinking、非 function 類工具、不支援的內容型別）時丟 `FirebaseAIOnDeviceNotAvailableException` 等（[OnDeviceGenerativeModelProvider](https://github.com/firebase/firebase-android-sdk/blob/f82c37e0a7ef36fd05f3e6cbdf31264e6b50f324/ai-logic/firebase-ai/src/main/kotlin/com/google/firebase/ai/generativemodel/OnDeviceGenerativeModelProvider.kt)）；在 `PREFER_ON_DEVICE` 下這個例外就觸發雲端 fallback。要求非文字輸出時直接改用雲端（只記警告）。
- `UsageMetadata` 有 prompt／candidates／total／cached token。官方說混合模式不要依賴 `countTokens`，因為本機與雲端算法不同。
- 自動函式呼叫回合上限預設 10。

**廠商專屬功能**：直接是具名型別（`ThinkingConfig`、Google Search 等工具）。

**重試**：`APIController` 沒找到自動重試；請求 timeout 預設 180 秒。

## 4. 本機推論：LiteRT-LM 與 ML Kit GenAI

**LiteRT-LM**（自帶模型檔）
- 形狀是**有狀態**的：`Engine`（載入模型）→ `Conversation`（保留對話）→ `sendMessage`／`sendMessageStream`／`sendMessageAsync`（[Kotlin 原始碼](https://github.com/google-ai-edge/LiteRT-LM/tree/03c9acd68df04111d6a93166ff58713faa897757/kotlin/java/com/google/ai/edge/litertlm)）。
- 內建工具呼叫迴圈，`automaticToolCalling` 預設 `true`；ADK 與 Koog 的 adapter 都關掉它，自己跑迴圈。
- [官方指南](https://ai.google.dev/edge/litert-lm/android)：有看圖／音訊（需設定對應 backend）；工具只對支援工具的模型有效；`initialize()` 可能花到約 10 秒，要在背景執行緒呼叫。
- `ModelInfo` 可查支援的模態（text／vision／audio／video）。context 上限用 `maxNumTokens` 設定。
- 無金鑰、無網路。模型檔的取得與更新由開發者負責。
- MediaPipe LLM Inference 的 Android 文件網址現在導向 LiteRT-LM 頁面。

**ML Kit GenAI／AICore**（系統內建 Gemini Nano）
- [Prompt API](https://developers.google.com/ml-kit/genai/prompt/android) 為 beta。
- [總覽頁](https://developers.google.com/ml-kit/genai)寫明兩個限制：
  - AICore 對每個 App 有推論配額：`ErrorCode.BUSY`（附 `retryDelay`）、`PER_APP_BATTERY_USE_QUOTA_EXCEEDED`（長期配額，官方說不要迴圈重試）。
  - **背景使用**：Embeddings 以外的 GenAI API 只供前景互動；**從背景呼叫（包含 UI 在背景時的 foreground service）可能被擋**，丟 `BACKGROUND_USE_BLOCKED`。
- 另有 [Agent API（`AgentRunner`）](https://developers.google.com/ml-kit/genai/agent/android)：在本機跑多步工具迴圈，目前要加入 AICore Developer Preview 才能用。實際可靠度**未驗證**。

## 5. Vercel AI SDK

**抽象與命名**
- 公開的規格 [`LanguageModelV4`](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/packages/provider/src/language-model/v4/language-model-v4.ts)：`doGenerate` 與 `doStream` 兩個方法，加上 `provider`、`modelId`、`supportedUrls`、`specificationVersion`（介面有版本號）。
- 訊息與回應是分型別的內容片段（text、file、reasoning、tool-call、tool-result 等）。
- 工具迴圈在上層的 `ai` 套件，不在 provider。

**附帶實作**：同 repo 大量一方套件；通用 [`openai-compatible`](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/packages/openai-compatible/src/openai-compatible-provider.ts)；[社群 provider](https://github.com/vercel/ai/tree/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/content/providers/05-community-providers) 含 Ollama、Browser AI、React Native Apple（本機）。有 middleware（`wrapLanguageModel`）可包裝模型。`customProvider` 的 `fallbackProvider` 是「查不到模型 ID 時找誰」，不是錯誤備援。

**預設**：沒有預設模型，但有**預設路由**：模型寫成字串時，走 `globalThis.AI_SDK_DEFAULT_PROVIDER`，沒設就走 Vercel AI Gateway（[resolve-model.ts](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/packages/ai/src/model/resolve-model.ts)）。

**金鑰與流量**
- provider 可給 `baseURL`、`apiKey`（可以是動態解析值）、`headers`、自訂 `fetch`；每次呼叫也可帶 `headers`。
- Gateway 用 `AI_GATEWAY_API_KEY` 或 Vercel OIDC。
- 即時語音：伺服器用長期金鑰換短效 token 給用戶端（[realtime 文件](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/content/docs/03-ai-sdk-core/36-realtime.mdx)）。

**能力**
- 規格裡沒找到能力宣告表。provider 遇到不支援的設定，在結果的 `warnings` 回報（[settings 文件](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/content/docs/03-ai-sdk-core/25-settings.mdx)），另有 `UnsupportedFunctionalityError`。
- 結構化輸出走 `responseFormat: json + schema`。
- [用量](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/packages/provider/src/language-model/v4/language-model-v4-usage.ts)很細：input（noCache／cacheRead／cacheWrite）、output（text／reasoning）、`raw`。
- context window 上限不在介面裡。

**廠商專屬功能**：共通的 `reasoning` 等級參數，加上以廠商名分區的 [`providerOptions`](https://github.com/vercel/ai/blob/768cd3ac4d4940cfe989a32d48dd3701d2ab835e/content/docs/02-foundations/06-provider-options.mdx)（非目前廠商的區塊會被忽略）。回程有 `providerMetadata`。

**重試**：在核心層，`maxRetries` 預設 2。provider 只負責把錯誤標成 `isRetryable`（408、409、429、5xx）。

## 6. OpenAI Agents SDK

**抽象與命名**：[`Model`](https://github.com/openai/openai-agents-python/blob/7c8a356e462b141acbf0a1e65804a4dc88188d0b/src/agents/models/interface.py)（`get_response`、`stream_response`、可選 `get_retry_advice`、`close`）與 `ModelProvider.get_model(name)`。輸入輸出直接用 OpenAI Responses API 的型別。介面註解要求每個工具呼叫要有唯一 call ID。

**附帶實作**（[模型文件](https://github.com/openai/openai-agents-python/blob/7c8a356e462b141acbf0a1e65804a4dc88188d0b/docs/models/index.md)）：OpenAI Responses、OpenAI Chat Completions、`MultiProvider`（依名稱前綴路由）；Any-LLM 與 LiteLLM adapter 標為 best-effort beta。非 OpenAI 廠商主要靠 OpenAI 相容端點。沒有本機推論實作。

**預設**：**有**隱含預設 `gpt-5.6-luna`；可用 `OPENAI_DEFAULT_MODEL` 或 `RunConfig` 改。

**金鑰與流量**：`OPENAI_API_KEY`、`OPENAI_BASE_URL`、`set_default_openai_client`。即使模型換成別家，追蹤資料預設仍上傳 OpenAI，沒有 OpenAI 金鑰會出現 401。

**能力**
- 走 Chat Completions 時，送不出去的 Responses 專屬欄位**預設靜默丟掉**；開 `strict_feature_validation=True` 才變錯誤。
- 不支援 JSON schema 的廠商會回 400；文件提醒這類廠商可能產出壞 JSON。要自己避免送不支援的工具或多模態內容。
- 有些相容端點的串流工具呼叫不可靠，提供 `buffer_streamed_tool_calls`（等整段完成才吐工具呼叫）。
- 部分後端要設 `include_usage=True` 才有用量。

**廠商專屬功能**：`ModelSettings` 具名欄位，加 `extra_args`／`extra_body`。

**重試**：**要明確開啟**。由 runner（跑 agent 迴圈的那層）依 `ModelSettings(retry=...)` 執行；已收到回應事件就不重送；每次嘗試可設 timeout。

## 7. Claude Agent SDK

- **沒有可替換模型層。** SDK 啟動 Claude Code 子程序跑 agent 迴圈；`Transport` 抽象是「跟子程序怎麼通訊」，不是換模型（且標為內部 API）。
- 只支援 Claude 模型。可換**供應路線**：Anthropic API、Bedrock、Vertex、Foundry、或自架 gateway（`ANTHROPIC_BASE_URL`）。官方[不支援經 gateway 接非 Claude 模型](https://code.claude.com/docs/en/llm-gateway)。
- 預設：`model` 可不給，有預設；有 `fallback_model` 選項。
- 金鑰：`ANTHROPIC_API_KEY`；建議的正式部署做法之一是[由容器外的代理注入金鑰](https://code.claude.com/docs/en/agent-sdk/hosting)；[`apiKeyHelper`](https://code.claude.com/docs/en/llm-gateway-connect) 指令可動態取得會輪替的憑證。第三方產品[不得提供 claude.ai 登入](https://code.claude.com/docs/en/agent-sdk/overview)（除非事先核准）。
- 重試：harness 內建，暫時性錯誤[最多 10 次、指數退避](https://code.claude.com/docs/en/errors)；回應講到一半的失敗不一定重試。

## 8. Pydantic AI

**抽象與命名**：三層分工（[models/overview](https://github.com/pydantic/pydantic-ai/blob/db81a3f9b83c15120a202f648125db932f3e8309/docs/models/overview.md)）：
- `Model`：講某一種 API 格式（`request`、`request_stream`、`count_tokens`）。
- `Provider`：認證與連線。
- `Profile`：某個模型或模型家族的特性與能力。

**附帶實作**：大量廠商；`OpenAICompatibleProvider` 接其他端點；Ollama、vLLM（自架）；`TestModel`／`FunctionModel` 供測試。

**預設**：沒有；建 agent 或執行時要給（常用 `"provider:model"` 字串）。

**金鑰與流量**：參數或環境變數（例 `OPENAI_API_KEY`）；可注入自訂 client；另有 [Pydantic AI Gateway](https://github.com/pydantic/pydantic-ai/blob/db81a3f9b83c15120a202f648125db932f3e8309/docs/gateway.md)（花費上限、BYOK）。

**能力**
- [`ModelProfile`](https://github.com/pydantic/pydantic-ai/blob/db81a3f9b83c15120a202f648125db932f3e8309/pydantic_ai_slim/pydantic_ai/profiles/__init__.py)：`supports_tools`、`supports_json_schema_output`、`supports_image_input` 等，開發者可查詢、可覆寫。
- 缺能力時在**送出前**丟 `ModelFeatureUnsupportedError`。
- 結構化輸出有三種模式（[output.md](https://github.com/pydantic/pydantic-ai/blob/db81a3f9b83c15120a202f648125db932f3e8309/docs/output.md)）：工具呼叫、原生 JSON schema、**寫進提示詞**（任何模型可用、最不可靠）。
- 用量含 cache 讀寫 token。

**廠商專屬功能**：各廠商的 model settings；thinking 另有跨廠商的 capability。

**重試**：多層。HTTP transport 層可換成會重試的；agent 層 [`RetryOnModelErrors`](https://github.com/pydantic/pydantic-ai/blob/db81a3f9b83c15120a202f648125db932f3e8309/docs/capabilities/retry-on-model-errors.md)（同模型重試）與 `ModelFallback`／`FallbackModel`（換模型，預設在 `ModelAPIError`）可疊加。各家錯誤先正規化成同一套例外（含 `retry_after`）。

## 9. LangChain4j

- **介面**：`ChatModel` 與 `StreamingChatModel` 是兩個分開的介面；實作覆寫 `doChat(ChatRequest)`（[ChatModel.java](https://github.com/langchain4j/langchain4j/blob/1201bbf7f02c20c71d7c98bfb4065e787a3aeec3/langchain4j-core/src/main/java/dev/langchain4j/model/chat/ChatModel.java)）。
- **實作**：同 repo 多個廠商模組，含 Ollama、LocalAI、Jlama 等本機選項。沒找到內建 fallback 鏈。
- **預設**：用 builder 建立模型；各 builder 是否自帶預設模型名**未驗證**。
- **金鑰**：`apiKey`、`baseUrl`；`customHeaders` 可給函式，[每次請求取新 token](https://github.com/langchain4j/langchain4j/blob/1201bbf7f02c20c71d7c98bfb4065e787a3aeec3/docs/docs/integrations/language-models/open-ai.md)。
- **能力**：`supportedCapabilities()` 目前只有 [`RESPONSE_FORMAT_JSON_SCHEMA`](https://github.com/langchain4j/langchain4j/blob/1201bbf7f02c20c71d7c98bfb4065e787a3aeec3/langchain4j-core/src/main/java/dev/langchain4j/model/chat/Capability.java)；不支援的參數或內容丟 `UnsupportedFeatureException`。用量是 `TokenUsage`。
- **專屬功能**：各廠商擴充 request parameters 與 builder 選項（細節**未驗證**）。
- **重試**：在模型層（`OpenAiChatModel` 的 `maxRetries` 預設 2）；例外分 `RetriableException`／`NonRetriableException`。
- **Android**：要 Java 17+；是否適合 Android **未驗證**。

## 10. LiteLLM

- **介面**：`completion()`／`acompletion()`，一律用 OpenAI 格式，`stream=True` 切串流。
- **實作**：[`litellm/llms/`](https://github.com/BerriAI/litellm/tree/1b47d9144bc67f860599ef06f625506da8039ed3/litellm/llms) 下約 170 個子項。另可跑成代理伺服器（gateway）。
- **預設**：每次呼叫要給 `model`。
- **金鑰**：環境變數或參數；代理模式發 [virtual key](https://docs.litellm.ai/docs/proxy/virtual_keys)（可設預算與速率限制），真金鑰留在伺服器。
- **能力**：靠一份[模型資料表](https://github.com/BerriAI/litellm/blob/1b47d9144bc67f860599ef06f625506da8039ed3/model_prices_and_context_window.json)（價格、context 上限、能力），有 `supports_function_calling` 等查詢函式。不支援的參數[預設丟例外](https://docs.litellm.ai/docs/completion/drop_params)，`drop_params=True` 改成丟掉參數（代理對 Claude Code／Codex 的請求預設丟掉）。部分情況會把工具定義**塞進提示詞模擬**（[utils.py](https://github.com/BerriAI/litellm/blob/1b47d9144bc67f860599ef06f625506da8039ed3/litellm/utils.py)，例如 Ollama 路徑）。
- **專屬功能**：轉成 OpenAI 形狀或額外參數透傳（細節**未驗證**）。
- **重試**：在 [Router](https://docs.litellm.ai/docs/routing)：重試、冷卻、依順序 fallback，context 超長可指定另一組 fallback。

## 11. opencode 與 Cline（BYOK 的寫程式 agent）

**opencode**
- 自有套件 [`@opencode/ai`](https://github.com/sst/opencode/tree/b22c3fd34bb5b5bc3a510ec73f74383df08cae39/packages/ai)：把「API 協定」（`protocols/`）和「廠商」（`providers/`）分開；`Model` 是[純資料](https://github.com/sst/opencode/blob/b22c3fd34bb5b5bc3a510ec73f74383df08cae39/packages/ai/src/model.ts)，帶 auth、capabilities、limits、cost。
- 模型目錄來自 [models.dev](https://models.dev)；自訂端點用 OpenAI 相容套件；任何目錄廠商可覆寫 `baseURL` 走代理（[providers.mdx](https://github.com/sst/opencode/blob/b22c3fd34bb5b5bc3a510ec73f74383df08cae39/services/site/src/docs/content/providers.mdx)）。
- 預設：用設定檔的 `model`；不可用時[退到「最新的可用支援模型」](https://github.com/sst/opencode/blob/b22c3fd34bb5b5bc3a510ec73f74383df08cae39/services/site/src/docs/content/models.mdx)。
- BYOK：使用者用 `/connect` 輸入憑證。金鑰儲存位置與加密**未驗證**。
- 重試：核心層 [`model-retry.ts`](https://github.com/sst/opencode/blob/b22c3fd34bb5b5bc3a510ec73f74383df08cae39/packages/core/src/model-retry.ts)，最多 10 次，2 秒起、每段上限 10 秒；`retry-after` 最多聽 15 分鐘。

**Cline**
- 介面 [`ApiHandler`](https://github.com/cline/cline/blob/fa6a3452b84b64cf6b04c59aebdb42f1386c540a/sdk/packages/llms/src/providers/handler.ts)：`createMessage(system, messages, tools)` **只有串流**，加 `getModel()`、`abort()`。底層建在 Vercel AI SDK 上。
- 30+ 廠商、OpenAI 相容、本機（Ollama／LM Studio），另有自家 `cline` 服務。BYOK。
- 模型能力與 context 上限來自內建目錄；接近上限時[自動摘要壓縮](https://github.com/cline/cline/blob/fa6a3452b84b64cf6b04c59aebdb42f1386c540a/docs/features/auto-compact.mdx)。
- 重試分工清楚：串流開始前由 AI SDK 重試（3 次）；串流中的錯誤另計（3 次）；agent 迴圈層再做整回合重試（3 次），並刻意不讓次數相乘。已有可見輸出或工具活動就不重放；認證錯誤、context 超長不重試（[agent-runtime.ts](https://github.com/cline/cline/blob/fa6a3452b84b64cf6b04c59aebdb42f1386c540a/sdk/packages/agents/src/agent-runtime.ts)、[ai-sdk.ts](https://github.com/cline/cline/blob/fa6a3452b84b64cf6b04c59aebdb42f1386c540a/sdk/packages/llms/src/providers/ai-sdk.ts)）。

---

## 對照總表

| 專案 | 介面形狀 | 實作／相容／本機／備援 | 預設 | 金鑰與路線 | 能力缺少時 | 專屬功能 | 重試位置 |
|---|---|---|---|---|---|---|---|
| Koog | `LLMClient`：execute＋executeStreaming | 多家；OpenAI 基底；LiteRT、Ollama；fallback 僅限「沒有該 client」 | 無 | apiKey、baseUrl、HTTP client | 丟例外 | 廠商 Params 子類＋任意欄位 | 模型層裝飾器（選用） |
| ADK Kotlin | `Model.generateContent(req, stream)` | Gemini、Firebase、OpenAI、Claude；LiteRT-LM、ML Kit；混合靠多 agent | Python 有 Gemini 預設 | apiKey；每請求 header 函式；Firebase | 模擬（schema＋工具）；ML Kit 靜默丟工具 | Gemini 型別 | 底層廠商 SDK |
| Firebase | `GenerativeModel`；不可外掛廠商 | Google 雲端＋Nano；四種混合模式 | 模型名必填 | Google 代理＋App Check | 丟例外或改走雲端 | 具名型別 | 沒找到 |
| LiteRT-LM／ML Kit | 有狀態 Conversation | 僅本機 | 自帶模型檔／系統模型 | 無 | 依模型；配額與背景限制丟錯 | 引擎設定 | 呼叫者自理 |
| Vercel | `doGenerate`＋`doStream` | 大量一方；openai-compatible；社群本機 | 字串走 Gateway | baseURL、headers、fetch、短效 token（即時） | warnings／例外 | `providerOptions` 分區 | 核心層，預設 2 |
| OpenAI Agents | `get_response`＋`stream_response` | OpenAI；相容端點；LiteLLM beta | 有（OpenAI 模型） | env、自訂 client | 部分靜默丟（可改嚴格） | `extra_args` | runner，需開啟 |
| Claude Agent SDK | 無可替換層 | 僅 Claude，多條路線 | 有 | env、gateway、apiKeyHelper | 不適用 | 原生 | harness 內建 |
| Pydantic AI | Model＋Provider＋Profile | 大量；相容；Ollama；Fallback | 無 | env、自訂 client、Gateway | 送出前丟例外；可選提示詞模式 | 廠商 settings | transport＋agent 層可疊 |
| LangChain4j | `ChatModel`／`StreamingChatModel` | 多模組；本機選項 | 未驗證 | apiKey、baseUrl、header 函式 | 丟例外 | 廠商參數 | 模型層，預設 2 |
| LiteLLM | `completion()` OpenAI 格式 | 最廣；代理；Router fallback | 無 | env、virtual key | 丟例外／丟參數／提示詞模擬 | 透傳 | Router |
| opencode | 協定與廠商分離 | models.dev 目錄；相容；本機 | 設定或最新可用 | BYOK、baseURL | 未驗證 | 型別化 options | 核心層 |
| Cline | 僅串流 `createMessage` | 30+；相容；本機 | 各 provider 有預設 | BYOK | 目錄判斷（細節未驗證） | 未驗證 | 請求／串流／agent 三層 |

---

## 跟「嵌在 Android 的 harness」有關的模式與取捨

這節是觀察與取捨，不是建議。

**A. 介面形狀**
- 三種：兩個方法（Koog、Vercel、OpenAI Agents）、一個方法加 `stream` 旗標（ADK、LiteLLM）、只有串流（Cline）。
- 只有串流：實作面最小，非串流由上層收集即可。兩個方法：不支援串流的後端要處理空缺（Koog 的做法是執行期丟錯）。
- 通用抽象多以「每次送完整歷史」為基本形狀（例外：OpenAI Agents 介面可帶 `previous_response_id`／`conversation_id`，讓伺服器保存對話）。LiteRT-LM 是有狀態 session，adapter 要自己管快取與重建（Koog 在模型、工具、取樣設定或系統指令改變時重建對話）。

**B. 能力宣告**
- 細緻清單（Koog、Pydantic AI、LiteLLM）：能在送出前擋下，但清單要隨新模型持續維護；手動接自訂模型的開發者要自己填對。
- 幾乎不宣告（ADK、Vercel、OpenAI Agents）：維護輕，但缺能力時在執行期才知道，或被靜默降級。
- 缺能力的處理有四種：丟錯、模擬（提示詞或假工具）、靜默丟棄、改用另一個模型。靜默丟棄對會「動手做事」的 agent 風險較高：模型看不到工具卻照樣回話。

**C. 金鑰與流量**
- 官方指引一致：不要把長期廠商金鑰放進手機 App（[OpenAI](https://help.openai.com/en/articles/5112595-best-practices-for-api-key-safety)、[Google Gemini](https://ai.google.dev/gemini-api/docs/api-key)）。
- 觀察到四條路：
  1. **Developer 自己的後端代理**：SDK 只需要可改的 base URL＋每請求 header 函式。控制力最高；Developer 要自己架、自己做防濫用。
  2. **託管代理＋裝置證明**（Firebase AI Logic＋App Check）：Developer 不用架伺服器；綁定該雲與該廠商。App Check 證明的是「App 是真的」，使用者層級的控管要另外靠速率限制或登入。
  3. **短效 token**：後端換發、手機直連。Gemini 的 [ephemeral token](https://ai.google.dev/gemini-api/docs/live-api/ephemeral-tokens) 目前只適用 Live API；官方也註明短效 token 仍可能被取出，只是降低風險。
  4. **BYOK**：User 自己給金鑰直連（opencode、Cline 的模式）。不需後端；但手機上要保管金鑰，且一般消費者通常沒有 API 金鑰（後半句是推論）。
- 「每請求取得憑證的函式」同時能服務 1、3、4；固定字串金鑰只能服務 4（或開發階段）。

**D. 本機與雲端混合**
- 唯一內建四種模式的是 Firebase；它兩個方向的觸發條件不對稱（本機失敗就上雲；雲端只有離線才下本機）。
- Firebase 與 ADK `FallbackModel` 都在「已吐出內容後」停止切換。
- 對多步 agent 迴圈，另一個問題是**迴圈中途換模型**：訊息歷史裡的廠商專屬資料（例如推論內容的簽章）未必能跨模型帶過去（推論；本次未逐家驗證）。
- 各家混合方式不同層：單次請求 fallback（Firebase）、agent 分工委派（ADK）、換模型的 agent 層能力（Pydantic AI）、Router（LiteLLM）。

**E. 背景執行**
- ML Kit／AICore 明說背景呼叫（含 foreground service、UI 在背景）可能被擋。這跟「Task 在 Host App 背景時要繼續跑」直接衝突；若本機路線走系統模型，需要處理這個錯誤。
- LiteRT-LM 在 App 自己的程序內跑，沒看到同類限制的文件說明；記憶體與耗電對背景存活的影響**未驗證**。
- 雲端路線在背景的問題是網路中斷與長時間串流。本次調查的專案沒有一個處理「Android 程序被系統殺掉後續跑」（它們多半不是為此設計；**未逐一驗證**）。

**F. 重試**
- 放模型層（Koog、LangChain4j、ADK 的 Gemini）：每個呼叫者自動受益；但模型層看不到「工具是否已執行」。
- 放 agent 層（OpenAI Agents、Vercel、Pydantic AI、Cline、opencode）：能依整回合狀態決定能否安全重放。
- 常見規則：已經有輸出就不重送、也不切換模型（Koog、Firebase、ADK `FallbackModel`、OpenAI Agents、Cline）。對會操作其他 App 的 agent，重複執行工具有實際副作用。
- 多層都重試時次數會相乘；Cline 在程式裡明確防這件事。
- 手機上長時間退避（opencode 最長聽 `retry-after` 15 分鐘、Claude 10 次）跟背景存活時間、耗電有取捨（推論）。

**G. OpenAI 相容通用實作**
- 多數通用框架都有（Firebase、Claude Agent SDK、LiteRT-LM 沒有）。一份程式覆蓋很多家與多數自架端點，也能指向 Developer 的代理。
- 代價：相容程度參差（OpenAI Agents 文件列出串流工具呼叫不穩、JSON schema 不支援、call ID 重複等問題），廠商專屬功能常拿不到。

**H. 廠商專屬功能**
- 兩種主流：型別化子類（Koog）與分區的任意選項包（Vercel `providerOptions`、OpenAI `extra_args`）。前者有編譯期檢查、每加一個功能要改 SDK；後者彈性大、打錯字不易發現。
- 回程資料也要有位置放（Vercel `providerMetadata`、`usage.raw`）。

**I. 預設值**
- 行動端／框架型多半要求明確選（Koog、Firebase、Pydantic AI、LiteLLM）。有隱含預設的多是廠商自家 SDK（OpenAI Agents、Claude、ADK Python），Vercel 則是預設到自家 gateway。
- 對嵌入式 SDK，隱含預設代表「User 的資料預設送到哪裡」由 SDK 決定（推論）。
