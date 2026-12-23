import { useCallback, useEffect, useMemo, useState } from "react";
import { api, ApiError } from "./api";

type Result<T> = { data: T; error: null } | { data: null; error: string; errorCode?: string };

/** Stop publishing results when the screen changes filters or unmounts. */
export function startApiRead<T>(path: string, publish: (result: Result<T>) => void) {
  let current = true;
  api<T>(path).then(
    (data) => {
      if (!current) return;
      if (data == null) publish({ data: null, error: "The server returned no data." });
      else publish({ data, error: null });
    },
    (e) => {
      if (current) publish({
        data: null,
        error: e instanceof Error ? e.message : String(e),
        ...(e instanceof ApiError ? { errorCode: e.code } : {}),
      });
    },
  );
  return () => { current = false; };
}

/** Only show a result for the current request, including during the render before effects run. */
export function useApiQuery<T>(path: string | null): {
  data: T | null; error: string | null; errorCode?: string; loading: boolean; reload: () => void;
} {
  const [revision, setRevision] = useState(0);
  const reload = useCallback(() => setRevision((n) => n + 1), []);
  const request = useMemo(() => ({ path, revision }), [path, revision]);
  const [last, setLast] = useState<{ request: typeof request; result: Result<T> } | null>(null);

  useEffect(() => {
    if (!request.path) return;
    return startApiRead<T>(request.path, (result) => setLast({ request, result }));
  }, [request]);

  const result = last?.request === request ? last.result : null;
  return { data: result?.data ?? null, error: result?.error ?? null, errorCode: result?.error ? result.errorCode : undefined, loading: !!path && !result, reload };
}
