"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import type { DragEvent, FormEvent, ReactNode } from "react";
import {
  Activity,
  AlertCircle,
  ArrowDownToLine,
  ArrowUpFromLine,
  CheckCircle2,
  Cpu,
  Download,
  Loader2,
  RefreshCw,
  UploadCloud,
  X,
  Zap,
} from "lucide-react";
import {
  MAX_NIO_UPLOAD_BYTES,
  downloadNioFile,
  fetchNioFiles,
  fetchNioStats,
  formatBytes,
  isSafeNioFileName,
  uploadNioFile,
  type NioFile,
  type NioStats,
} from "./api";

type QueueStatus = "waiting" | "uploading" | "done" | "failed";

interface QueueItem {
  id: string;
  file: File;
  status: QueueStatus;
  message?: string;
}

const STATS_INTERVAL_MS = 1000;

function queueProblem(file: File): string | null {
  if (!isSafeNioFileName(file.name)) return "Invalid characters in filename";
  if (file.size > MAX_NIO_UPLOAD_BYTES) return "Over the 500 MB limit";
  return null;
}

export function NioFileSharingPanel() {
  const [files, setFiles] = useState<NioFile[] | null>(null);
  const [stats, setStats] = useState<NioStats | null>(null);
  const [statsError, setStatsError] = useState(false);
  const [loading, setLoading] = useState(true);
  const [queue, setQueue] = useState<QueueItem[]>([]);
  const [busy, setBusy] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [downloading, setDownloading] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const inputRef = useRef<HTMLInputElement>(null);

  const refresh = useCallback(async (signal?: AbortSignal) => {
    setLoading(true);
    try {
      setFiles(await fetchNioFiles(signal));
      setError(null);
    } catch (cause) {
      if (cause instanceof Error && cause.name === "AbortError") return;
      setError(cause instanceof Error ? cause.message : "Could not load the shared files.");
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }, []);

  useEffect(() => {
    // Initial load: state is only set after the request settles (loading starts as true).
    const controller = new AbortController();
    fetchNioFiles(controller.signal)
      .then((result) => {
        setFiles(result);
        setError(null);
      })
      .catch((cause: unknown) => {
        if (cause instanceof Error && cause.name === "AbortError") return;
        setError(cause instanceof Error ? cause.message : "Could not load the shared files.");
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, []);

  // Live server counters: shows several transfers running at once on one selector thread.
  useEffect(() => {
    let disposed = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const controller = new AbortController();
    async function poll() {
      try {
        const next = await fetchNioStats(controller.signal);
        if (!disposed) {
          setStats(next);
          setStatsError(false);
        }
      } catch {
        if (!disposed) setStatsError(true);
      } finally {
        if (!disposed) timer = setTimeout(poll, STATS_INTERVAL_MS);
      }
    }
    void poll();
    return () => {
      disposed = true;
      controller.abort();
      if (timer) clearTimeout(timer);
    };
  }, []);

  function addFiles(list: FileList | null) {
    if (!list || list.length === 0) return;
    const added = Array.from(list).map((file, index) => ({
      id: `${Date.now()}-${index}-${file.name}`,
      file,
      status: "waiting" as const,
    }));
    setQueue((current) => [...current.filter((item) => item.status !== "done"), ...added]);
    setError(null);
    setNotice(null);
  }

  function handleDrop(event: DragEvent<HTMLLabelElement>) {
    event.preventDefault();
    setDragging(false);
    if (!busy) addFiles(event.dataTransfer.files);
  }

  function updateItem(id: string, patch: Partial<QueueItem>) {
    setQueue((current) => current.map((item) => (item.id === id ? { ...item, ...patch } : item)));
  }

  async function uploadAll(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const pending = queue.filter((item) => item.status === "waiting" || item.status === "failed");
    const ready = pending.filter((item) => !queueProblem(item.file));
    if (ready.length === 0) {
      setError("Add at least one valid file before uploading.");
      return;
    }
    setBusy(true);
    setError(null);
    setNotice(null);
    // Every file is sent at the same time; the NIO server multiplexes them on one thread.
    const results = await Promise.allSettled(ready.map(async (item) => {
      updateItem(item.id, { status: "uploading", message: undefined });
      try {
        const result = await uploadNioFile(item.file);
        updateItem(item.id, { status: "done", message: `SHA-256 ${result.sha256.slice(0, 16)}…` });
      } catch (cause) {
        updateItem(item.id, { status: "failed", message: cause instanceof Error ? cause.message : "Upload failed" });
        throw cause;
      }
    }));
    const failed = results.filter((result) => result.status === "rejected").length;
    const succeeded = results.length - failed;
    if (succeeded > 0) setNotice(`Uploaded ${succeeded} file${succeeded === 1 ? "" : "s"} in parallel through the NIO server.`);
    if (failed > 0) setError(`${failed} upload${failed === 1 ? "" : "s"} failed. See the queue for details.`);
    if (inputRef.current) inputRef.current.value = "";
    setBusy(false);
    await refresh();
  }

  async function download(file: NioFile) {
    setDownloading(file.fileName);
    setError(null);
    setNotice(null);
    try {
      const blob = await downloadNioFile(file.fileName);
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement("a");
      anchor.href = url;
      anchor.download = file.fileName;
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 60_000);
      setNotice(`Downloaded ${file.fileName} (sent with zero-copy FileChannel.transferTo).`);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "Download failed.");
    } finally {
      setDownloading(null);
    }
  }

  const activeTransfers = stats ? stats.activeUploads + stats.activeDownloads : 0;
  const pendingCount = queue.filter((item) => item.status === "waiting" || item.status === "failed").length;
  const online = stats !== null && !statsError;

  return (
    <div className="mt-7 space-y-6">
      <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-4">
        <StatCard
          label="Active transfers"
          icon={<Activity size={16} className={activeTransfers > 0 ? "text-emerald-600" : "text-slate-400"} />}
          value={stats ? String(activeTransfers) : "—"}
          detail={stats ? `${stats.activeUploads} up · ${stats.activeDownloads} down · peak ${stats.peakConcurrentTransfers}` : "Waiting for server"}
          highlight={activeTransfers > 0}
        />
        <StatCard
          label="Server I/O threads"
          icon={<Cpu size={16} className="text-[#2563EB]" />}
          value={online ? "1" : "—"}
          detail={online && stats ? stats.selectorThread : statsError ? "NIO server offline" : "Connecting…"}
          mono
        />
        <StatCard
          label="Completed"
          icon={<CheckCircle2 size={16} className="text-[#2563EB]" />}
          value={stats ? String(stats.completedUploads + stats.completedDownloads) : "—"}
          detail={stats ? `${stats.completedUploads} uploads · ${stats.completedDownloads} downloads · ${stats.failedTransfers} failed` : "—"}
        />
        <StatCard
          label="Data moved"
          icon={<Zap size={16} className="text-[#2563EB]" />}
          value={stats ? formatBytes(stats.bytesReceived + stats.bytesSent) : "—"}
          detail={stats ? `${formatBytes(stats.bytesReceived)} in · ${formatBytes(stats.bytesSent)} out` : "—"}
        />
      </div>

      <div className="grid items-start gap-6 xl:grid-cols-[0.9fr_1.15fr]">
        <section aria-labelledby="nio-upload-heading" className="theme-card theme-border rounded-2xl border p-5 sm:p-6">
          <p className="text-xs font-bold uppercase tracking-[0.14em] text-[#2563EB]">Parallel upload</p>
          <h3 id="nio-upload-heading" className="mt-1.5 text-lg font-bold tracking-tight text-slate-900">
            Send several files at once
          </h3>
          <p className="mt-2 text-xs leading-5 text-slate-500">
            Pick or drop multiple files. They upload at the same time, and the server handles every connection on a single{" "}
            <code className="font-mono">Selector</code> thread with non-blocking <code className="font-mono">SocketChannel</code>s.
          </p>

          <form className="mt-5 space-y-4" onSubmit={uploadAll}>
            <label
              htmlFor="nio-files"
              onDragEnter={(event) => { event.preventDefault(); if (!busy) setDragging(true); }}
              onDragOver={(event) => { event.preventDefault(); if (!busy && !dragging) setDragging(true); }}
              onDragLeave={() => setDragging(false)}
              onDrop={handleDrop}
              className={`group flex cursor-pointer flex-col items-center justify-center rounded-2xl border-2 border-dashed px-5 py-8 text-center transition ${
                dragging ? "border-[#2563EB] theme-selected" : "theme-border theme-subtle hover:border-[#2563EB]"
              } ${busy ? "pointer-events-none opacity-60" : ""}`}
            >
              <span className="flex h-11 w-11 items-center justify-center rounded-xl bg-blue-50 text-[#2563EB] transition group-hover:scale-105 dark:bg-blue-950/50">
                <UploadCloud size={22} />
              </span>
              <span className="mt-3 text-sm font-semibold text-slate-900">
                {dragging ? "Drop your files here" : "Drop files here, or click to browse"}
              </span>
              <span className="mt-1 text-xs text-slate-500">Multiple files · up to 500 MB each</span>
              <input
                ref={inputRef}
                id="nio-files"
                className="sr-only"
                type="file"
                multiple
                onChange={(event) => addFiles(event.currentTarget.files)}
                disabled={busy}
              />
            </label>

            {queue.length > 0 && (
              <ul className="space-y-2" aria-label="Upload queue">
                {queue.map((item) => {
                  const problem = queueProblem(item.file);
                  return (
                    <li key={item.id} className="theme-subtle theme-border flex items-center justify-between gap-3 rounded-xl border p-3">
                      <div className="min-w-0">
                        <p className="truncate text-sm font-semibold text-slate-900" title={item.file.name}>{item.file.name}</p>
                        <p className="mt-0.5 truncate text-xs text-slate-500">
                          {formatBytes(item.file.size)}
                          {" · "}
                          <QueueLabel status={item.status} problem={problem} message={item.message} />
                        </p>
                      </div>
                      {item.status === "uploading" ? (
                        <Loader2 size={16} className="shrink-0 animate-spin text-[#2563EB]" />
                      ) : item.status === "done" ? (
                        <CheckCircle2 size={16} className="shrink-0 text-emerald-600" />
                      ) : (
                        <button
                          type="button"
                          onClick={() => setQueue((current) => current.filter((entry) => entry.id !== item.id))}
                          disabled={busy}
                          aria-label={`Remove ${item.file.name}`}
                          className="theme-hover flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-slate-400 transition hover:text-slate-700 disabled:opacity-40"
                        >
                          <X size={16} />
                        </button>
                      )}
                    </li>
                  );
                })}
              </ul>
            )}

            <button
              type="submit"
              disabled={busy || pendingCount === 0}
              className="theme-primary inline-flex h-11 w-full items-center justify-center gap-2 rounded-xl px-5 text-sm font-semibold shadow-sm transition disabled:cursor-not-allowed disabled:opacity-45"
            >
              {busy ? (
                <><Loader2 size={16} className="animate-spin" /> Uploading in parallel…</>
              ) : (
                <><ArrowUpFromLine size={15} /> Upload {pendingCount > 0 ? pendingCount : ""} file{pendingCount === 1 ? "" : "s"}</>
              )}
            </button>
          </form>

          <div className="theme-subtle theme-border mt-4 rounded-xl border p-3.5">
            <p className="text-[10px] font-bold uppercase tracking-[0.14em] text-slate-500">Transfer pipeline</p>
            <ol className="mt-2 flex flex-wrap items-center gap-1.5 text-xs text-slate-600">
              <li className="theme-surface theme-border rounded-lg border px-2.5 py-1 font-medium">1. Browser</li>
              <li aria-hidden="true" className="text-slate-400">→</li>
              <li className="theme-surface theme-border rounded-lg border px-2.5 py-1 font-medium">2. Gateway :8080</li>
              <li aria-hidden="true" className="text-slate-400">→</li>
              <li className="rounded-lg bg-blue-50 px-2.5 py-1 font-semibold text-[#2563EB] dark:bg-blue-950/50">
                3. NIO Selector :5005
              </li>
            </ol>
          </div>
        </section>

        <section aria-labelledby="nio-files-heading" className="theme-card theme-border rounded-2xl border p-5 sm:p-6">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <p className="text-xs font-bold uppercase tracking-[0.14em] text-slate-500">Shared storage</p>
              <h3 id="nio-files-heading" className="mt-1.5 flex items-center gap-2 text-lg font-bold tracking-tight text-slate-900">
                <span>Available files</span>
                {files && (
                  <span className="rounded-full bg-blue-50 px-2.5 py-0.5 text-xs font-semibold text-[#2563EB] dark:bg-blue-950/50">
                    {files.length}
                  </span>
                )}
              </h3>
            </div>
            <button
              type="button"
              onClick={() => void refresh()}
              disabled={loading}
              className="theme-surface theme-border theme-hover inline-flex h-9 items-center gap-1.5 rounded-xl border px-3.5 text-xs font-semibold text-slate-700 transition disabled:opacity-50"
            >
              <RefreshCw size={14} className={loading ? "animate-spin" : ""} />
              {loading ? "Refreshing…" : "Refresh list"}
            </button>
          </div>

          {error && (
            <div role="alert" className="mt-4 flex items-start justify-between gap-3 rounded-xl border border-red-200 bg-red-50 px-4 py-3 text-sm text-red-800 dark:border-red-900/80 dark:bg-red-950/40 dark:text-red-200">
              <div className="flex items-start gap-2.5">
                <AlertCircle size={16} className="mt-0.5 shrink-0 text-red-600 dark:text-red-400" />
                <span>{error}</span>
              </div>
              <button type="button" onClick={() => setError(null)} aria-label="Dismiss error" className="shrink-0 rounded-lg p-1 text-red-500 hover:bg-red-100 dark:hover:bg-red-900/40">
                <X size={14} />
              </button>
            </div>
          )}

          {notice && (
            <div role="status" className="mt-4 flex items-start justify-between gap-3 rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-900 dark:border-emerald-900/80 dark:bg-emerald-950/40 dark:text-emerald-200">
              <div className="flex items-start gap-2.5">
                <CheckCircle2 size={16} className="mt-0.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
                <span>{notice}</span>
              </div>
              <button type="button" onClick={() => setNotice(null)} aria-label="Dismiss notice" className="shrink-0 rounded-lg p-1 text-emerald-600 hover:bg-emerald-100 dark:text-emerald-400 dark:hover:bg-emerald-900/40">
                <X size={14} />
              </button>
            </div>
          )}

          {files === null ? (
            <p className="mt-6 text-sm text-slate-500">{loading ? "Loading files…" : "The NIO file service is unavailable. Is the Gateway running?"}</p>
          ) : files.length === 0 ? (
            <p className="mt-6 text-sm text-slate-500">No files yet. Upload some to share them with everyone on the network.</p>
          ) : (
            <ul className="mt-4 divide-y divide-slate-200 dark:divide-slate-800">
              {files.map((file) => (
                <li key={file.fileName} className="flex items-center justify-between gap-3 py-3">
                  <div className="min-w-0">
                    <p className="truncate text-sm font-semibold text-slate-900" title={file.fileName}>{file.fileName}</p>
                    <p className="mt-0.5 truncate font-mono text-[11px] text-slate-500" title={file.sha256}>
                      {formatBytes(file.size)} · SHA-256 {file.sha256.slice(0, 20)}…
                    </p>
                  </div>
                  <button
                    type="button"
                    onClick={() => void download(file)}
                    disabled={downloading !== null}
                    className="theme-surface theme-border theme-hover inline-flex h-9 shrink-0 items-center gap-1.5 rounded-xl border px-3 text-xs font-semibold text-slate-700 transition disabled:opacity-50"
                  >
                    {downloading === file.fileName ? <Loader2 size={14} className="animate-spin" /> : <Download size={14} />}
                    Download
                  </button>
                </li>
              ))}
            </ul>
          )}

          <p className="mt-4 flex items-center gap-1.5 text-xs text-slate-500">
            <ArrowDownToLine size={13} />
            Downloads stream from disk to socket with <code className="font-mono">FileChannel.transferTo</code>.
          </p>
        </section>
      </div>
    </div>
  );
}

function StatCard({ label, icon, value, detail, highlight = false, mono = false }: {
  label: string;
  icon: ReactNode;
  value: string;
  detail: string;
  highlight?: boolean;
  mono?: boolean;
}) {
  return (
    <div className="theme-card theme-border rounded-2xl border p-5">
      <div className="flex items-center justify-between">
        <p className="text-xs font-medium text-slate-500">{label}</p>
        {icon}
      </div>
      <p className={`mt-2 text-2xl font-bold tracking-tight ${highlight ? "text-emerald-600" : "text-slate-900"}`}>{value}</p>
      <p className={`mt-1 truncate text-xs text-slate-500 ${mono ? "font-mono" : ""}`} title={detail}>{detail}</p>
    </div>
  );
}

function QueueLabel({ status, problem, message }: { status: QueueStatus; problem: string | null; message?: string }) {
  if (status === "done") return <span className="font-medium text-emerald-600 dark:text-emerald-400">Uploaded · {message}</span>;
  if (status === "uploading") return <span className="font-medium text-[#2563EB]">Uploading…</span>;
  if (status === "failed") return <span className="font-medium text-red-600 dark:text-red-400">{message ?? "Failed"}</span>;
  if (problem) return <span className="font-medium text-amber-600 dark:text-amber-400">{problem}</span>;
  return <span className="font-medium text-emerald-600 dark:text-emerald-400">Ready</span>;
}
