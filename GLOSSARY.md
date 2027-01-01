# Inquiry

An agent harness SDK embedded in Android apps. The agent loop and its tools run on the phone itself.

## Language

### Parties

**Host App**:
The Android app that embeds the SDK and runs the harness inside its own process.
_Avoid_: client app, integrating app

**Target App**:
Any other installed app the agent acts on, which does not embed the SDK.
_Avoid_: third-party app, external app

**Developer**:
The person who builds a Host App and integrates the SDK.
_Avoid_: integrator, customer

**User**:
The person holding the phone, who grants authorizations and whose screen the agent must respect.
_Avoid_: end user, operator

### Agent

**Harness**:
The on-device agent loop plus the tools and policies it runs with; the core of the SDK.
_Avoid_: runtime, engine, framework

**Task**:
A unit of work handed to the harness, either by the User through a UI or by the Developer's code.
_Avoid_: job, request, prompt

**Conversation**:
A chain of Tasks where each follow-up Task continues from the history of the one before it.
_Avoid_: session, thread, chat

**Trace**:
The execution timeline of one Task. It shows the Developer where the Harness spent time, waited, failed or was interrupted, even if nobody watched the Task as it ran.
_Avoid_: Task history, Conversation history, event log

**File ID**:
A reference to a file that Host Tools and App Integration tools can share within one Conversation. A follow-up Task can refer to the same file even if the User needs to grant access again.
_Avoid_: file path, URI

**Host Tool**:
An existing Host App function the Developer registers so the agent can call it directly.
_Avoid_: plugin, action, skill

**Model Client**:
The swappable part through which the Harness calls a model, whether the model runs in the cloud or on the phone.
_Avoid_: Model Provider, LLM client, backend, adapter

**Vendor CLI**:
An official command-line program from a model vendor that the User installs and signs in to with their own subscription; a Model Client can reach a model through it.
_Avoid_: subscription client, CLI wrapper, bridge

### Acting on Target Apps

**App Integration**:
Acting on a Target App through a programmatic channel it already offers, such as an Intent or a published API. Reading or writing shared system data, such as contacts or the calendar, is not App Integration: it has no Target App.
_Avoid_: deep link (that is one kind), API call

**UI Operation**:
Acting on a Target App by reading and driving its on-screen interface through an accessibility service, after the User authorizes it.
_Avoid_: screen automation, RPA, clicking

**Screen Takeover**:
Any act that brings a Target App to the foreground and so takes the screen away from what the User was looking at, whether App Integration or UI Operation causes it.
_Avoid_: foreground switch

**Sensitive Screen**:
A screen reserved for the User because it contains protected information or requires personal authentication. The agent cannot observe or operate it, even with a Target App Grant or Approval.
_Avoid_: sensitive app, sensitive action

### Authorization

**Target App Grant**:
The User's consent for the agent to act on one particular Target App, by App Integration or UI Operation. This consent alone does not authorize the agent to share data with that app.
_Avoid_: app permission, app consent

**Approval**:
The User's consent, given while a Task waits, for one specific action the agent is about to take.
_Avoid_: confirmation, authorization (too broad)

**Rejection**:
The User's refusal of an Approval or a Target App Grant; the agent learns only that the User refused.
_Avoid_: denial, cancel (that stops the whole Task)

**Consequential Action**:
A UI Operation action that is hard to undo, such as sending, paying, deleting, publishing or buying; it needs an Approval every time, whatever the Target App Grant says.
_Avoid_: dangerous action, sensitive action, high-risk action
