import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { ApiError, api, openStream, sessionStore } from '../api/client';
import type { AlertUnread, FleetSummary, LiveVehicle, Role, User } from '../api/types';

/** The signed-in user, or null. `ready` is false until a stored session has been checked. */
export function useSession() {
  return useSyncExternalStore(sessionStore.subscribe, sessionStore.get);
}

export const canEdit = (role: Role | undefined) => role === 'TENANT_ADMIN' || role === 'DISPATCHER';

export type Loaded<T> = { data: T | undefined; error: string | null; loading: boolean; reload: () => void };

/** Loads on mount and whenever `deps` change; `reload` loads again and keeps the old data on screen meanwhile. */
export function useLoad<T>(load: () => Promise<T>, deps: unknown[]): Loaded<T> {
  const [data, setData] = useState<T>();
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [tick, setTick] = useState(0);
  const loader = useRef(load);
  loader.current = load;
  useEffect(() => {
    let current = true;
    setLoading(true);
    loader.current().then(
      value => {
        if (!current) return;
        setData(value);
        setError(null);
        setLoading(false);
      },
      (failure: unknown) => {
        if (!current) return;
        setError(failure instanceof ApiError ? failure.message : 'The server could not be reached.');
        setLoading(false);
      },
    );
    return () => {
      current = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, tick]);
  const reload = useCallback(() => setTick(value => value + 1), []);
  return { data, error, loading, reload };
}

/** Runs an action and reports what the server said if it refuses. */
export function useAction() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const run = useCallback(async (action: () => Promise<unknown>) => {
    setBusy(true);
    setError(null);
    try {
      await action();
      return true;
    } catch (failure) {
      setError(failure instanceof ApiError ? failure.message : 'The server could not be reached.');
      return false;
    } finally {
      setBusy(false);
    }
  }, []);
  return { busy, error, run, clearError: () => setError(null) };
}

export type StreamState = 'connecting' | 'live' | 'retrying' | 'off';

type Live = {
  vehicles: LiveVehicle[];
  byId: Map<number, LiveVehicle>;
  summary: FleetSummary | undefined;
  stream: StreamState;
  /** When the last change arrived over the stream. */
  updatedAt: number | null;
  refreshSummary: () => void;
  /** Alerts this user has not seen; `latestId` is what to mark as seen. */
  alerts: AlertUnread;
  /** Goes up whenever the client has a new alert or the user's count was read again: lists reload on it. */
  alertsVersion: number;
  refreshAlerts: () => void;
};

const LiveContext = createContext<Live>({
  vehicles: [],
  byId: new Map(),
  summary: undefined,
  stream: 'off',
  updatedAt: null,
  refreshSummary: () => undefined,
  alerts: { count: 0, latestId: 0 },
  alertsVersion: 0,
  refreshAlerts: () => undefined,
});

export const useLive = () => useContext(LiveContext);

/**
 * The client's vehicles, kept current by the live stream: everything on connect, then the vehicles that changed.
 * The day's figures are read again every minute and when a vehicle changes status. The count of unseen alerts is
 * read again when the stream says the client has a new one, and every minute in case the stream is down.
 */
export function LiveFleet({ user, children }: { user: User; children: ReactNode }) {
  const [byId, setById] = useState<Map<number, LiveVehicle>>(new Map());
  const [stream, setStream] = useState<StreamState>('connecting');
  const [updatedAt, setUpdatedAt] = useState<number | null>(null);
  const [summary, setSummary] = useState<FleetSummary>();
  const [summaryTick, setSummaryTick] = useState(0);
  const [alerts, setAlerts] = useState<AlertUnread>({ count: 0, latestId: 0 });
  const [alertsTick, setAlertsTick] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    void openStream(
      '/stream/positions',
      {
        onState: setStream,
        onEvent: (event, data) => {
          if (event === 'snapshot') {
            setById(new Map((data as LiveVehicle[]).map(vehicle => [vehicle.id, vehicle])));
            setUpdatedAt(Date.now());
          } else if (event === 'vehicles') {
            const changed = data as LiveVehicle[];
            setById(previous => {
              const next = new Map(previous);
              let statusChanged = false;
              for (const vehicle of changed) {
                if (previous.get(vehicle.id)?.status !== vehicle.status) statusChanged = true;
                next.set(vehicle.id, vehicle);
              }
              if (statusChanged) setSummaryTick(value => value + 1);
              return next;
            });
            setUpdatedAt(Date.now());
          } else if (event === 'removed') {
            setById(previous => {
              const next = new Map(previous);
              for (const id of data as number[]) next.delete(id);
              return next;
            });
          } else if (event === 'alerts') {
            setAlertsTick(value => value + 1);
          }
        },
      },
      controller.signal,
    );
    return () => controller.abort();
  }, [user.id]);

  useEffect(() => {
    let current = true;
    api.get<FleetSummary>('/fleet/summary').then(value => current && setSummary(value), () => undefined);
    const timer = setInterval(() => setSummaryTick(value => value + 1), 60_000);
    return () => {
      current = false;
      clearInterval(timer);
    };
  }, [summaryTick]);

  useEffect(() => {
    let current = true;
    api.get<AlertUnread>('/alerts/unread').then(value => current && setAlerts(value), () => undefined);
    const timer = setInterval(() => setAlertsTick(value => value + 1), 60_000);
    return () => {
      current = false;
      clearInterval(timer);
    };
  }, [alertsTick]);

  const value = useMemo<Live>(
    () => ({
      vehicles: [...byId.values()].sort((a, b) => a.regNo.localeCompare(b.regNo)),
      byId,
      summary,
      stream,
      updatedAt,
      refreshSummary: () => setSummaryTick(tick => tick + 1),
      alerts,
      alertsVersion: alertsTick,
      refreshAlerts: () => setAlertsTick(tick => tick + 1),
    }),
    [byId, summary, stream, updatedAt, alerts, alertsTick],
  );
  return <LiveContext.Provider value={value}>{children}</LiveContext.Provider>;
}

/** Re-renders every `ms`, for "5 min ago" labels and the clock. */
export function useNow(ms = 30_000) {
  const [now, setNow] = useState(Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), ms);
    return () => clearInterval(timer);
  }, [ms]);
  return now;
}
