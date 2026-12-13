import type { TokenPair, User } from './types';

/**
 * The one place that talks to the backend: holds the session, attaches the access token, renews it, and turns
 * error responses into ApiError.
 *
 * The access token lives in memory only. The refresh token is kept in localStorage so a reload or a second tab
 * stays signed in. Refresh tokens are single-use (using one twice ends the session, which is how theft is
 * noticed), so renewal is serialised: one at a time in this tab, and one tab at a time through the Web Locks
 * API, each taking the newest token from storage.
 */

const BASE: string = (import.meta.env.VITE_API_BASE_URL ?? '').replace(/\/$/, '');
const STORAGE_KEY = 'ift.session';

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message);
  }
}

type Stored = { refreshToken: string; user: User };
type Session = { user: User | null; ready: boolean };

let accessToken: string | null = null;
let accessExpiresAt = 0;
let session: Session = { user: null, ready: false };
const listeners = new Set<() => void>();

function readStored(): Stored | null {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    return raw ? (JSON.parse(raw) as Stored) : null;
  } catch {
    return null;
  }
}

function setSession(next: Session) {
  session = next;
  listeners.forEach(listener => listener());
}

/** Why the user is back at the sign-in page, when the application sent them there. Kept until the next sign-in. */
let signInNotice: string | null = null;
export const getSignInNotice = () => signInNotice;

function accept(pair: TokenPair) {
  signInNotice = null;
  accessToken = pair.accessToken;
  accessExpiresAt = Date.parse(pair.accessTokenExpiresAt);
  localStorage.setItem(STORAGE_KEY, JSON.stringify({ refreshToken: pair.refreshToken, user: pair.user } satisfies Stored));
  setSession({ user: pair.user, ready: true });
}

function clear() {
  accessToken = null;
  accessExpiresAt = 0;
  localStorage.removeItem(STORAGE_KEY);
  setSession({ user: null, ready: true });
}

export const sessionStore = {
  subscribe(listener: () => void) {
    listeners.add(listener);
    return () => listeners.delete(listener);
  },
  get: () => session,
};

async function problem(response: Response): Promise<ApiError> {
  let message = `Request failed (${response.status})`;
  try {
    const body = await response.json();
    if (typeof body?.detail === 'string') message = body.detail;
    else if (typeof body?.title === 'string') message = body.title;
  } catch {
    // no JSON body
  }
  if (response.status === 429) message = 'Too many attempts. Wait a few minutes and try again.';
  return new ApiError(response.status, message);
}

let renewing: Promise<boolean> | null = null;

/** Gets a new access token. False when the session is over (the user must sign in again). */
function renew(): Promise<boolean> {
  renewing ??= (async () => {
    try {
      const run = async () => {
        const stored = readStored();
        if (!stored) return false;
        const response = await fetch(`${BASE}/api/v1/auth/refresh`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken: stored.refreshToken }),
        });
        if (response.status === 401 || response.status === 400) {
          clear();
          return false;
        }
        if (!response.ok) throw await problem(response);
        accept((await response.json()) as TokenPair);
        return true;
      };
      return navigator.locks ? await navigator.locks.request('ift-token-refresh', run) : await run();
    } finally {
      renewing = null;
    }
  })();
  return renewing;
}

/** A valid access token, renewed when it is about to run out. Null when signed out. */
export async function freshToken(): Promise<string | null> {
  if (accessToken && accessExpiresAt - Date.now() > 20_000) return accessToken;
  return (await renew()) ? accessToken : null;
}

/** Called once at start: picks a stored session up again. */
export async function restoreSession() {
  if (!readStored()) {
    setSession({ user: null, ready: true });
    return;
  }
  try {
    await renew();
  } catch {
    // The server is unreachable: keep the stored session and let the screens show their own errors.
    setSession({ user: readStored()?.user ?? null, ready: true });
  }
}

export async function login(email: string, password: string) {
  const response = await fetch(`${BASE}/api/v1/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password }),
  });
  if (!response.ok) {
    throw response.status === 401 ? new ApiError(401, 'Wrong e-mail address or password.') : await problem(response);
  }
  accept((await response.json()) as TokenPair);
}

export async function logout() {
  const stored = readStored();
  clear();
  if (stored) {
    await fetch(`${BASE}/api/v1/auth/logout`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ refreshToken: stored.refreshToken }),
    }).catch(() => undefined);
  }
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  for (let attempt = 0; ; attempt++) {
    const token = await freshToken();
    if (!token) throw new ApiError(401, 'Signed out');
    const response = await fetch(`${BASE}/api/v1${path}`, {
      method,
      headers: { Authorization: `Bearer ${token}`, ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    if (response.status === 401 && attempt === 0) {
      // The token was refused although it had time left (password changed, role changed): renew once.
      accessToken = null;
      continue;
    }
    if (response.status === 401) {
      clear();
      throw new ApiError(401, 'Signed out');
    }
    if (!response.ok) throw await problem(response);
    if (response.status === 204 || response.status === 202) return undefined as T;
    const text = await response.text();
    return (text ? JSON.parse(text) : undefined) as T;
  }
}

export const api = {
  get: <T>(path: string) => request<T>('GET', path),
  post: <T>(path: string, body?: unknown) => request<T>('POST', path, body ?? {}),
  put: <T>(path: string, body?: unknown) => request<T>('PUT', path, body ?? {}),
  del: <T = void>(path: string) => request<T>('DELETE', path),
};

/**
 * Changes the signed-in user's own password. The server ends every session of the user, this one included, so the
 * user is taken to the sign-in page to sign in with the new password.
 */
export async function changePassword(currentPassword: string, newPassword: string) {
  await api.post('/me/password', { currentPassword, newPassword });
  signInNotice = 'Password changed. Sign in with the new password.';
  clear();
}

/**
 * Saves a file the server produces (a report as CSV). Fetched with the access token in a header and handed to the
 * browser as a blob, so the token never appears in a link.
 */
export async function download(path: string, fallbackName: string) {
  const token = await freshToken();
  if (!token) throw new ApiError(401, 'Signed out');
  const response = await fetch(`${BASE}/api/v1${path}`, { headers: { Authorization: `Bearer ${token}` } });
  if (!response.ok) throw await problem(response);
  const named = /filename="?([^";]+)"?/.exec(response.headers.get('Content-Disposition') ?? '')?.[1];
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = named ?? fallbackName;
  document.body.append(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

/** Query string from the values that are set. */
export function query(params: Record<string, string | number | boolean | null | undefined>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== null && value !== undefined && value !== '' && value !== false) search.set(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : '';
}

export type StreamHandlers = {
  onEvent: (event: string, data: unknown) => void;
  onState: (state: 'connecting' | 'live' | 'retrying') => void;
};

/**
 * Server-Sent Events over fetch, so the access token travels in a header and never in the URL (the browser's
 * EventSource cannot send headers). Reconnects by itself; the server ends a stream with an "expired" event when
 * the token runs out, and the next connection carries a fresh one.
 */
export async function openStream(path: string, handlers: StreamHandlers, signal: AbortSignal) {
  let delay = 1_000;
  while (!signal.aborted) {
    handlers.onState('connecting');
    try {
      const token = await freshToken();
      if (!token) return;
      const response = await fetch(`${BASE}/api/v1${path}`, {
        headers: { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' },
        signal,
      });
      if (response.status === 401) {
        accessToken = null;
        continue;
      }
      if (!response.ok || !response.body) throw await problem(response);
      handlers.onState('live');
      delay = 1_000;
      const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
      let buffer = '';
      let expired = false;
      while (!expired) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += value;
        let end: number;
        while ((end = buffer.indexOf('\n\n')) >= 0) {
          const block = buffer.slice(0, end);
          buffer = buffer.slice(end + 2);
          let event = 'message';
          let data = '';
          for (const line of block.split('\n')) {
            if (line.startsWith('event: ')) event = line.slice(7);
            else if (line.startsWith('data: ')) data += line.slice(6);
          }
          if (event === 'expired') {
            expired = true;
            accessToken = null;
          } else if (data) {
            handlers.onEvent(event, JSON.parse(data));
          }
        }
      }
      await reader.cancel().catch(() => undefined);
      if (expired) continue;
    } catch (error) {
      if (signal.aborted) return;
      if (error instanceof ApiError && error.status === 403) return;
    }
    handlers.onState('retrying');
    await new Promise(resolve => setTimeout(resolve, delay));
    delay = Math.min(delay * 2, 15_000);
  }
}
