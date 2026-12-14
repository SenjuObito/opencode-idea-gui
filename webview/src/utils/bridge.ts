import { isJavaFqcnCandidate, normalizeFileNavigationTarget, parseFileLinkTarget } from './linkify';
import { registerHostEvents } from './hostEventRegistry';
import { getTabStore } from '../store/tabStore';

const BRIDGE_UNAVAILABLE_WARNED = new Set<string>();
const SAFE_BROWSER_PROTOCOLS = /^(https?|mailto):/i;

/** Regex to detect path traversal: matches ".." as a path segment, not as part of filenames */
const PATH_TRAVERSAL_REGEX = /(^|[\\/])\.\.($|[\\/])/;
const CONTROL_CHAR_REGEX = /[\u0000-\u001f]/;

type ResolveFilePathCallback = (resolvedPath: string | null) => void;

interface PendingResolveEntry {
  callbacks: ResolveFilePathCallback[];
  timeoutId: ReturnType<typeof setTimeout>;
}

// Upper-bound on how long we wait for the JCEF backend to answer a
// resolve_file_path request. Without this, a dropped bridge message,
// closed project, or backend exception would leak the callback forever
// and let the Map grow unbounded over a long session.
const RESOLVE_FILE_PATH_TIMEOUT_MS = 5000;

const resolveFilePathCallbacks = new Map<string, PendingResolveEntry>();
let resolveFilePathHandlerInstalled = false;

function flushPendingCallbacks(path: string, resolvedPath: string | null) {
  const entry = resolveFilePathCallbacks.get(path);
  if (!entry) {
    return;
  }
  clearTimeout(entry.timeoutId);
  resolveFilePathCallbacks.delete(path);
  entry.callbacks.forEach((cb) => {
    try {
      cb(resolvedPath);
    } catch {
      // A misbehaving subscriber must not block siblings from receiving
      // the resolved path or the null-on-timeout signal.
    }
  });
}

function installResolveFilePathHandler() {
  if (resolveFilePathHandlerInstalled) {
    return;
  }

  const handler = (json: string) => {
    try {
      const data = JSON.parse(json) as { path?: string; resolvedPath?: string | null };
      const path = data.path;
      const resolvedPath = data.resolvedPath ?? null;
      if (!path) {
        return;
      }
      flushPendingCallbacks(path, resolvedPath);
    } catch {
      // Silently ignore malformed JSON from backend
    }
  };
  registerHostEvents({ 'files.path.resolved': handler });

  resolveFilePathHandlerInstalled = true;
}

/**
 * Resolve a file path asynchronously with a callback.
 * Multiple callers for the same path share a single backend request.
 */
export const resolveFilePathWithCallback = (
  filePath: string,
  callback: ResolveFilePathCallback,
): void => {
  if (!filePath) {
    callback(null);
    return;
  }
  const normalizedPath = normalizeFileNavigationTarget(filePath);
  if (!normalizedPath || !isValidOpenFileTarget(normalizedPath)) {
    callback(null);
    return;
  }

  installResolveFilePathHandler();

  const existing = resolveFilePathCallbacks.get(normalizedPath);
  if (existing) {
    resolveFilePathCallbacks.set(normalizedPath, {
      callbacks: [...existing.callbacks, callback],
      timeoutId: existing.timeoutId,
    });
    return;
  }

  const timeoutId = setTimeout(() => {
    flushPendingCallbacks(normalizedPath, null);
  }, RESOLVE_FILE_PATH_TIMEOUT_MS);

  resolveFilePathCallbacks.set(normalizedPath, {
    callbacks: [callback],
    timeoutId,
  });
  sendWindowCommand('resolve_file_path', normalizedPath);
};

/**
 * Validate mutating file paths don't contain traversal patterns.
 * Defense-in-depth: backend also validates using canonical paths.
 */
const isValidMutatingPath = (filePath: string): boolean => {
  if (!filePath) return false;
  let decodedPath: string;
  try {
    decodedPath = decodeURIComponent(filePath);
  } catch {
    console.debug('[bridge] isValidMutatingPath: decodeURIComponent failed for:', filePath);
    return false;
  }
  if (CONTROL_CHAR_REGEX.test(filePath) || CONTROL_CHAR_REGEX.test(decodedPath)) {
    return false;
  }
  return !PATH_TRAVERSAL_REGEX.test(filePath) && !PATH_TRAVERSAL_REGEX.test(decodedPath);
};

/**
 * Navigation-only file opening supports relative paths like ../foo.ts and path:line.
 */
const isValidOpenFileTarget = (filePath: string): boolean => {
  if (!filePath) return false;
  let decodedPath: string;
  try {
    decodedPath = decodeURIComponent(filePath);
  } catch {
    console.debug('[bridge] isValidOpenFileTarget: decodeURIComponent failed for:', filePath);
    return false;
  }

  return !CONTROL_CHAR_REGEX.test(filePath) && !CONTROL_CHAR_REGEX.test(decodedPath);
};

const isValidFqcn = (className: string): boolean => {
  const trimmed = className?.trim();
  if (!trimmed || CONTROL_CHAR_REGEX.test(trimmed)) {
    return false;
  }

  return isJavaFqcnCandidate(trimmed);
};

const callBridge = (payload: string) => {
  const fn = window.sendToJava;
  if (typeof fn !== 'function') {
    console.error(`[bridge] callBridge: window.sendToJava NOT available, payload=${payload.substring(0, 100)}`);
    BRIDGE_UNAVAILABLE_WARNED.add(payload);
    return false;
  }
  try {
    fn(payload);
    return true;
  } catch (err) {
    console.error(`[bridge] callBridge: sendToJava threw, payload=${payload.substring(0, 100)}`, err);
    return false;
  }
};

export const sendBridgeEvent = (event: string, content = '') => {
  return callBridge(`${event}:${content}`);
};

export function createTabRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

/**
 * Send one tab-scoped command. The stable tab id is mandatory: the host never
 * falls back to "the active tab". `requestId` makes a replay idempotent after a
 * webview reload.
 */
export const sendTabCommand = (
  tabId: string,
  command: string,
  payload: Record<string, unknown> = {},
): boolean => {
  if (!tabId || !command) return false;
  // The tab commands travel on the same envelope as every other command.
  return sendBridgeEvent('host_command', JSON.stringify({
    v: 2,
    type: command,
    requestId: createTabRequestId(),
    tabId,
    sessionId: null,
    payload,
  }));
};

/**
 * The v2 command envelope (docs/full-refactor-architecture-plan.md §7.1).
 *
 * Identity travels with the command: the host validates the version, the tab
 * id, the command id and the session binding before the command runs, and
 * rejects it back to the sending tab when any of them does not add up.
 *
 * <p>{@code requestId} is the envelope's command idempotency key. A payload may
 * carry its own {@code requestId} (a question/plan request, a context-usage
 * request, ...); that is a domain id and must never be replaced by this one.</p>
 */
export interface HostCommandEnvelope {
  v: 2;
  type: string;
  requestId: string;
  /** The owning tab, or null for a window-level command. */
  tabId: string | null;
  sessionId: string | null;
  /** Object for a structured command, a bare string for a single-value one. */
  payload: unknown;
}

/**
 * Send one v2 command.
 *
 * @param tabId     the owning tab; mandatory — the host never guesses
 * @param type      command type, e.g. `session.send`
 * @param payload   command content; domain ids such as a prompt request id stay here
 * @param sessionId the canonical session, when the tab is already bound
 */
export const sendHostCommand = (
  tabId: string,
  type: string,
  payload: Record<string, unknown> = {},
  sessionId?: string | null,
): boolean => {
  // A prompt reply may name only the session: the host resolves the tab from
  // the session the prompt belongs to.
  if ((!tabId && !sessionId) || !type) return false;

  const envelope: HostCommandEnvelope = {
    v: 2,
    type,
    requestId: createTabRequestId(),
    tabId,
    sessionId: sessionId ?? null,
    payload,
  };
  // Every command travels on one transport: the host routes it by its type.
  return sendBridgeEvent('host_command', JSON.stringify(envelope));
};

/**
 * Stop the turn of one tab.
 *
 * The tab id is mandatory: the host refuses an interrupt that does not say
 * what it stops, because stopping "whatever is running" is how one tab's stop
 * button used to kill another tab's turn.
 */
export const sendInterrupt = (
  options: { tabId?: string | null; sessionId?: string | null } = {},
): boolean => {
  const tabStore = getTabStore();
  const ownerTabId = options.sessionId
    ? tabStore.findIdBySession(options.sessionId)
    : null;
  const tabId = options.tabId
    ?? ownerTabId
    ?? tabStore.getActiveTabId()
    ?? '';
  // The interrupt is a command like every other: it names the tab it stops.
  return sendHostCommand(tabId, 'session.interrupt', {}, options.sessionId ?? null);
};

/**
 * Send a command that belongs to a session.
 *
 * <p>The tab that owns the session is resolved here, so the host receives a
 * command that names both. A command without a tab cannot be routed and is
 * refused by the host.</p>
 */
export const sendSessionCommand = (
  type: string,
  sessionId: string | null | undefined,
  payload: Record<string, unknown> = {},
): boolean => {
  // The store exists from module load, while the tab strip's external facade
  // only appears after mount: reading it here keeps early commands from being
  // dropped.
  const tabStore = getTabStore();
  const tabId = sessionId
    ? tabStore.findIdBySession(sessionId)
    : tabStore.getActiveTabId();
  if (!tabId) {
    console.warn(`[bridge] dropped the ${type} command: no tab owns the session`);
    return false;
  }
  return sendHostCommand(tabId, type, payload, sessionId ?? null);
};

/**
 * Send a window-level command: one that belongs to no tab.
 *
 * <p>The command catalog keeps these separate on purpose. A settings change
 * that names a tab would be applied to that tab's session, while the panel that
 * sent it is showing the whole project.</p>
 */
export const sendWindowCommand = (
  type: string,
  payload: unknown = {},
): boolean => {
  if (!type) return false;
  const envelope: HostCommandEnvelope = {
    v: 2,
    type,
    requestId: createTabRequestId(),
    tabId: null,
    sessionId: null,
    payload,
  };
  return sendBridgeEvent('host_command', JSON.stringify(envelope));
};


/** Send a debug log from the webview to the Extension Host Debug Console and file log. */
export const cardDebugLog = (...args: unknown[]) => {
  try {
    const msg = args.map((a) => (typeof a === 'string' ? a : JSON.stringify(a))).join(' ');
    console.warn('[cardDebug]', msg);
    sendBridgeEvent('cardDebug', msg);
  } catch {
    // Silently ignore — this is debug logging
  }
};

export const resolveFilePath = (filePath?: string) => {
  if (!filePath) {
    return;
  }
  const normalizedPath = normalizeFileNavigationTarget(filePath);
  if (!normalizedPath || !isValidOpenFileTarget(normalizedPath)) {
    return;
  }
  sendWindowCommand('resolve_file_path', normalizedPath);
};

export const openFile = (filePath?: string, lineStart?: number, lineEnd?: number) => {
  if (!filePath) {
    return;
  }
  const normalizedPath = normalizeFileNavigationTarget(filePath);
  if (!normalizedPath || !isValidOpenFileTarget(normalizedPath)) {
    return;
  }

  const parsedTarget = parseFileLinkTarget(normalizedPath);
  const pathOnly = parsedTarget?.path ?? normalizedPath;
  const resolvedLineStart = lineStart ?? parsedTarget?.lineStart;
  const resolvedLineEnd = lineEnd ?? parsedTarget?.lineEnd;

  let path = pathOnly;
  if (resolvedLineStart !== undefined && Number.isFinite(resolvedLineStart) && resolvedLineStart > 0) {
    path = (resolvedLineEnd !== undefined && Number.isFinite(resolvedLineEnd) && resolvedLineEnd > 0)
      ? `${pathOnly}:${resolvedLineStart}-${resolvedLineEnd}`
      : `${pathOnly}:${resolvedLineStart}`;
  }
  sendWindowCommand('open_file', path);
};

export const openClass = (className?: string) => {
  const trimmed = className?.trim();
  if (!trimmed || !isValidFqcn(trimmed)) {
    return;
  }

  sendWindowCommand('open_class', trimmed);
};

export const openBrowser = (url?: string) => {
  if (!url) {
    return;
  }
  // Defense-in-depth: only allow http, https, and mailto protocols.
  // file: and javascript: are explicitly rejected even though markdown
  // sanitization should strip them before they reach this point.
  if (!SAFE_BROWSER_PROTOCOLS.test(url)) {
    return;
  }
  sendWindowCommand('open_browser', url);
};

export const sendToJava = (message: string, payload: any = {}) => {
  const payloadStr = typeof payload === 'string' ? payload : JSON.stringify(payload);
  sendBridgeEvent(message, payloadStr);
};

export const refreshFile = (filePath: string) => {
  if (!filePath) return;
  sendToJava('refresh_file', { filePath });
};

export const showDiff = (filePath: string, oldContent: string, newContent: string, title?: string) => {
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('show_diff', { filePath, oldContent, newContent, title });
};

export const showMultiEditDiff = (
  filePath: string,
  edits: Array<{ oldString: string; newString: string; replaceAll?: boolean }>,
  currentContent?: string
) => {
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('show_multi_edit_diff', { filePath, edits, currentContent });
};

/**
 * Show editable diff view for a file
 * Opens IDEA's native diff view where user can selectively accept/reject changes
 * @param filePath - Absolute path to the file
 * @param operations - Array of edit operations
 * @param status - File status: 'A' (added) or 'M' (modified)
 */
export const showEditableDiff = (
  filePath: string,
  operations: Array<{ oldString: string; newString: string; replaceAll?: boolean }>,
  status: 'A' | 'M'
) => {
  // Security: Validate file path (defense-in-depth, backend also validates)
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('show_editable_diff', { filePath, operations, status });
};

/**
 * Show edit preview diff (current content → after edit)
 * Used to preview the effect before executing edits
 * @param filePath - Absolute path to the file
 * @param edits - Array of edit operations to preview
 * @param title - Optional title for the diff view
 */
export const showEditPreviewDiff = (
  filePath: string,
  edits: Array<{ oldString: string; newString: string; replaceAll?: boolean }>,
  title?: string
) => {
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('show_edit_preview_diff', { filePath, edits, title });
};

/**
 * Show edit full diff (original content → modified content)
 * Used to show complete file comparison before and after modification
 * @param filePath - Absolute path to the file
 * @param oldString - The original string that was replaced
 * @param newString - The new string that replaced the original
 * @param originalContent - Optional cached original file content (for full file diff)
 * @param replaceAll - Whether to replace all occurrences
 * @param title - Optional title for the diff view
 */
export const showEditFullDiff = (
  filePath: string,
  oldString: string,
  newString: string,
  originalContent?: string,
  replaceAll?: boolean,
  title?: string
) => {
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('show_edit_full_diff', { filePath, oldString, newString, originalContent, replaceAll, title });
};

/**
 * Show interactive diff view with Apply/Reject buttons
 * Based on the official Claude Code JetBrains plugin implementation
 * @param filePath - Absolute path to the file
 * @param newFileContents - The proposed new content for the file
 * @param tabName - Optional name for the diff tab
 * @param isNewFile - Whether this is a new file (no original content)
 */
export const showInteractiveDiff = (
  filePath: string,
  newFileContents: string,
  tabName?: string,
  isNewFile?: boolean
) => {
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('show_interactive_diff', { filePath, newFileContents, tabName, isNewFile: isNewFile ?? false });
};

/**
 * Undo changes for a single file
 * @param filePath - Absolute path to the file
 * @param status - File status: 'A' (added), 'M' (modified) or 'D' (deleted)
 * @param operations - Array of edit operations to reverse
 */
export const undoFileChanges = (
  filePath: string,
  status: 'A' | 'M' | 'D',
  operations: Array<{ oldString: string; newString: string; replaceAll?: boolean }>
) => {
  // Security: Validate file path (defense-in-depth, backend also validates)
  if (!isValidMutatingPath(filePath)) {
    return;
  }
  sendToJava('undo_file_changes', { filePath, status, operations });
};
