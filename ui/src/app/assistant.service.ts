import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable, Observer } from 'rxjs';
import { Router } from '@angular/router';
import { AuthService } from './auth.service';

/** Init payload returned by GET /api/v1/assistant/init. The UI uses this to
 *  render the empty-state hint, drive friendly-label mapping for tool cards,
 *  and warn when the configured provider is Ollama (no reasoning visibility). */
export interface AssistantInit {
  toolCount: number;
  toolNames: string[];
  workflowReference: string;
  provider: string;
  model: string;
  extendedThinking: boolean;
}

/** A chat-role message in the conversation history sent to the agent. */
export interface ChatMessage {
  role: 'user' | 'assistant';
  content: string;
  /** Assistant only: the question card shown on that turn. The server replays
   *  it as the `ask_user` tool call and result the model saw live, so a past
   *  card is never represented as prose the model could copy as text.
   *  `submitted` says whether the next user message is the card's
   *  `header: answer` lines or a reply typed in chat. */
  askUser?: { questions: AskUserQuestion[]; submitted: boolean };
  /** Assistant only: the turn's finished tool calls, in order. Replayed by the
   *  server as the tool_use / tool_result pairs the model saw live, so later
   *  turns know what was already listed, created or tested. Never rendered. */
  toolCalls?: HistoryToolCall[];
}

/** One prior tool call as it travels in the outbound history. `truncated`
 *  says the result was shortened for history (the server tells the model to
 *  call the tool again for the full output); `synthetic` marks a card the
 *  model saw as waiting text live (schema proposal, secret request), which
 *  the server replays instead of `result`. */
export interface HistoryToolCall {
  id: string;
  name: string;
  input: any;
  result: string;
  isError: boolean;
  truncated?: boolean;
  synthetic?: boolean;
}

/** Metadata for a file staged via POST /api/v1/assistant/attachment. The raw
 *  bytes stay server-side keyed by `attachmentId`; only this handle + sample
 *  travel through the chat. The agent passes `attachmentId` to file tools and
 *  the server substitutes the bytes. */
export interface StagedAttachment {
  attachmentId: string;
  filename: string;
  detectedType: string;
  byteSize: number;
  sample: string;
}

/** SSE event types streamed back from POST /api/v1/assistant/chat. The agent
 *  loop emits these in order; the component renders each one into the
 *  document-style chat layout. */
/** One question on an `ask_user` card (validated and normalised server-side:
 *  header <= 12 chars, 2-8 options, multiSelect defaulted). */
export interface AskUserQuestion {
  header: string;
  question: string;
  /** Absent or empty for a free-text question (the card shows a text box). */
  /** `exclusive`: a None / no change / skip option on a multiSelect question;
   *  picking it clears the others and picking another clears it. */
  options?: { label: string; description: string; exclusive?: boolean }[];
  multiSelect: boolean;
  /** `destination` on the question that asks where data should land. */
  kind?: 'destination';
  /** Server-attached, live event only: supported destinations this install
   *  cannot use yet. Shown as chips under the options; never options. */
  notSetUp?: NotSetUpDestination[];
}

/** One "Also supported, not set up here" chip on a destination question.
 *  `needs`: `secret` (a connection secret is missing) or `service` (the
 *  bundled service is not running on this install). */
export interface NotSetUpDestination {
  name: string;
  label: string;
  needs: 'secret' | 'service' | string;
}

/** One column of a `schema_proposal`: the recommended type and its evidence. */
export interface SchemaProposalField {
  name: string;
  type: string;
  samples?: string[];
  /** Why the column stayed `string`: the server sends the value that blocked
   *  a type, `{value, blocked}`. A plain string is tolerated too. */
  stringReason?: { value: string; blocked: string } | string | null;
  /** Thin-evidence note (too few values to type it). */
  note?: string | null;
}

/** One item on a `rule_proposal` card: a data-quality check or a
 *  transformation in plain words, and the confirmed column it covers. */
export interface RuleProposalItem {
  text: string;
  column?: string;
}

export type AssistantEvent =
  | { type: 'iteration_start' }
  | { type: 'thinking_delta'; text: string }
  | { type: 'text_delta'; text: string }
  | { type: 'tool_use_start'; id: string; name: string }
  /** Progress while the model composes a tool call's input — `chars` is the
   *  size of one streamed chunk; accumulate for a live size counter. */
  | { type: 'input_delta'; id: string; chars: number }
  | { type: 'tool_use'; id: string; name: string; input: any }
  | { type: 'tool_result'; id: string; name: string; result: string; isError: boolean }
  /** Synthetic event: agent called `request_tap_secret_from_user`. The UI renders
   *  an inline credentials form on the matching tool card. Values never enter
   *  the chat — they go straight to /api/v1/secrets on submit. */
  | { type: 'secret_request'; id: string; secretName: string; fieldNames: string[]; reason: string }
  /** Synthetic event: agent called `ask_user`. The UI renders an inline
   *  question card on the matching tool card; answers are posted as the
   *  user's next message in `header: answer` lines. Assistant only. */
  | { type: 'ask_user'; id: string; questions: AskUserQuestion[] }
  /** `propose_pipeline_schema` returned a proposal. The Assistant renders an
   *  inline card on the matching tool card: preview rows (the server sends at
   *  most 5; `recordsTruncated` means the tap produced more), then a
   *  type grid unless `typeGrid` is false (vector store: preview only). */
  | { type: 'schema_proposal'; id: string; tap: string; typeGrid: boolean; sampleRowCount: number; fields: SchemaProposalField[]; preview: any[]; recordsTruncated?: boolean }
  /** Synthetic event: agent called `propose_pipeline_rules` (checkpoint 2).
   *  The Assistant renders an editable list card on the matching tool card;
   *  Confirm posts the ticked items as the next user message. Assistant only. */
  | { type: 'rule_proposal'; id: string; kind: 'data_quality' | 'transformation'; pipeline: string; items: RuleProposalItem[] }
  /** Configuration chat only: a mutating tool proposed a change. The UI shows
   *  `summary` with Confirm / Cancel; Confirm re-posts with `token`. */
  | { type: 'confirm_request'; id: string; tool: string; summary: string; token: string }
  /** Transient system message — surfaced inline as a small pill, not as part
   *  of the assistant's textual response. Currently used when the model is
   *  downgraded mid-request (e.g. Opus → Sonnet after sustained overload). */
  | { type: 'notice'; message: string }
  /** The model call failed transiently and the server is retrying it
   *  (`attempt` of `max`): drop what the failed attempt streamed this
   *  iteration and show a status until the retry streams. */
  | { type: 'retrying'; attempt: number; max: number; reason: string }
  | { type: 'done' }
  | { type: 'error'; message: string };

@Injectable({ providedIn: 'root' })
export class AssistantService {
  constructor(private http: HttpClient, private auth: AuthService, private router: Router) { }

  /** Warm the MCP client caches server-side and grab the tool catalog. */
  init(): Observable<AssistantInit> {
    return this.http.get<AssistantInit>('/api/v1/assistant/init');
  }

  /** Stage a dropped file server-side. Returns the handle + a content sample;
   *  the bytes are cached server-side (tenant-scoped, TTL'd) and referenced by
   *  `attachmentId` on the next chat turn. Uses HttpClient so the apiKey/auth
   *  interceptors apply (unlike the SSE `chat` fetch path). */
  stageAttachment(file: File): Observable<StagedAttachment> {
    const form = new FormData();
    form.append('file', file, file.name);
    return this.http.post<StagedAttachment>('/api/v1/assistant/attachment', form);
  }

  /** Open a streaming chat connection. Uses `fetch` with a ReadableStream reader
   *  rather than the native EventSource because EventSource does not support
   *  POST bodies — the conversation history goes in the request body.
   *
   *  Returns an Observable<AssistantEvent>; unsubscribing aborts the fetch and
   *  cancels the server-side agent loop (the AssistantAPIController's
   *  emitter.onCompletion / onError flips the cancellation flag).
   */
  chat(messages: ChatMessage[], attachments: { attachmentId: string }[] = []): Observable<AssistantEvent> {
    return new Observable<AssistantEvent>((observer: Observer<AssistantEvent>) => {
      const controller = new AbortController();
      const headers: Record<string, string> = {
        'Content-Type': 'application/json',
        'Accept': 'text/event-stream'
      };
      // Mirror the apiKeyInterceptor: attach x-api-key only when user-auth
      // is off. With user-auth on, the session cookie carries identity and
      // the server bypasses the key check on cookie-authenticated requests.
      // The native fetch() used here for SSE streaming doesn't go through
      // the Angular interceptor, so we duplicate the gate locally.
      if (!this.auth.userAuthEnabled) {
        const apiKey = localStorage.getItem('datris-api-key');
        if (apiKey) headers['x-api-key'] = apiKey;
      }

      fetch('/api/v1/assistant/chat', {
        method: 'POST',
        credentials: 'include',
        headers,
        body: JSON.stringify({ messages, attachments }),
        signal: controller.signal
      }).then(async (response) => {
        if (!response.ok) {
          // A 401 here means the session timed out mid-chat. This fetch() path
          // bypasses the Angular interceptors, so mirror authErrorInterceptor:
          // clear the user and bounce to login instead of leaving the chat wedged.
          if (response.status === 401 && this.auth.userAuthEnabled) {
            this.auth.clearUser();
            this.router.navigate(['/login']);
          }
          const text = await response.text().catch(() => '');
          observer.next({ type: 'error', message: 'HTTP ' + response.status + ': ' + text.substring(0, 400) });
          observer.complete();
          return;
        }
        if (!response.body) {
          observer.next({ type: 'error', message: 'No response body for streaming chat' });
          observer.complete();
          return;
        }
        await this.readSseStream(response.body, observer);
      }).catch((err) => {
        if (err && err.name === 'AbortError') {
          // Clean unsubscribe — no event needed.
          return;
        }
        observer.next({ type: 'error', message: (err && err.message) || 'Network error' });
        observer.complete();
      });

      return () => {
        try { controller.abort(); } catch { /* ignore */ }
      };
    });
  }

  /** Parse a Server-Sent Events stream line-by-line and forward parsed events to
   *  the observer. SSE events are framed as:
   *
   *      event: text_delta\n
   *      data: {"type":"text_delta","text":"..."}\n
   *      \n
   *
   *  We mostly only need the `data:` payload — its `type` field matches the
   *  event name and tells us what kind of AssistantEvent it is.
   */
  private async readSseStream(body: ReadableStream<Uint8Array>, observer: Observer<AssistantEvent>): Promise<void> {
    const reader = body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        // SSE frames are separated by blank lines (\n\n). Process all complete
        // frames currently in the buffer; leave any partial frame for the next chunk.
        let sep = buffer.indexOf('\n\n');
        while (sep !== -1) {
          const frame = buffer.substring(0, sep);
          buffer = buffer.substring(sep + 2);
          this.dispatchFrame(frame, observer);
          sep = buffer.indexOf('\n\n');
        }
      }
      // Flush any trailing partial frame just in case (typically empty).
      if (buffer.trim().length > 0) this.dispatchFrame(buffer, observer);
    } finally {
      observer.complete();
    }
  }

  private dispatchFrame(frame: string, observer: Observer<AssistantEvent>): void {
    // A frame is one or more `field: value` lines. We only care about `data:`.
    const lines = frame.split('\n');
    for (const line of lines) {
      if (line.startsWith('data:')) {
        const payload = line.substring(5).trim();
        if (!payload || payload === '[DONE]') continue;
        try {
          const evt = JSON.parse(payload) as AssistantEvent;
          observer.next(evt);
        } catch {
          // Malformed event line — skip. Could happen if the server flushes mid-write.
        }
      }
    }
  }
}
